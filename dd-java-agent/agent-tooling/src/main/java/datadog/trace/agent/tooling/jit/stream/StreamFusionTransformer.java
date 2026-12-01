package datadog.trace.agent.tooling.jit.stream;

import java.io.IOException;
import java.io.InputStream;
import java.lang.instrument.ClassFileTransformer;
import java.nio.charset.StandardCharsets;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Fuses simple stream pipelines at class-load time.
 *
 * <p>A pipeline such as {@code list.stream().filter(p).map(f).collect(toList())} is rewritten in
 * place, without moving any code: {@code stream()} becomes a source check, each intermediate
 * operation becomes a hook that keeps its argument on the stack, and the terminal becomes an {@code
 * invokedynamic} linked to a class generated for that call site. See {@code StreamFusion} in the
 * bootstrap for the runtime side.
 *
 * <p>Only methods that call a stream terminal are parsed and analyzed; all other methods are copied
 * byte for byte. Frames are recomputed only for rewritten methods, and a method is left unchanged
 * if a type needed for its frames can't be resolved from class files.
 */
public final class StreamFusionTransformer implements ClassFileTransformer {
  private static final Logger log = LoggerFactory.getLogger(StreamFusionTransformer.class);

  private static final AtomicInteger SITE_IDS = new AtomicInteger();

  static final AtomicLong FUSED_PIPELINES = new AtomicLong();
  static final AtomicLong REWRITTEN_CLASSES = new AtomicLong();
  static final AtomicLong SKIPPED_FOR_FRAMES = new AtomicLong();
  static final AtomicLong FAILED_CLASSES = new AtomicLong();

  private static final byte[] STREAM_PACKAGE =
      "java/util/stream/".getBytes(StandardCharsets.US_ASCII);

  private static final Set<String> TERMINALS =
      new HashSet<>(
          Arrays.asList(
              "collect",
              "anyMatch",
              "allMatch",
              "noneMatch",
              "findFirst",
              "findAny",
              "forEach",
              "sum"));

  private static final String[] EXCLUDED_PREFIXES = {
    "java/", "jdk/", "sun/", "com/sun/", "datadog/", "com/datadog/", "net/bytebuddy/"
  };

  static int nextSiteId() {
    return SITE_IDS.incrementAndGet();
  }

  @Override
  public byte[] transform(
      ClassLoader loader,
      String name,
      Class<?> classBeingRedefined,
      ProtectionDomain protectionDomain,
      byte[] bytes) {
    if (null == name || null == loader || null != classBeingRedefined || isExcluded(name)) {
      return null;
    }
    if (!contains(bytes, STREAM_PACKAGE)) {
      return null; // cheap pre-check before parsing the constant pool
    }
    try {
      return rewrite(loader, name, bytes);
    } catch (Throwable e) {
      FAILED_CLASSES.incrementAndGet();
      log.debug("Stream fusion skipped {} after an unexpected failure", name, e);
      return null;
    }
  }

  byte[] rewrite(ClassLoader loader, String name, byte[] bytes) {
    ClassReader reader = new ClassReader(bytes);
    if (reader.readUnsignedShort(6) < 51) {
      return null; // invokedynamic needs class file version 51 or later
    }
    if (!referencesTerminal(reader)) {
      return null;
    }

    // pass 1 (streaming): which methods call a stream terminal? only those get a tree
    Set<String> marked = new HashSet<>();
    ClassNode header = new ClassNode();
    reader.accept(
        new ClassVisitor(Opcodes.ASM9) {
          @Override
          public void visit(
              int version,
              int access,
              String className,
              String signature,
              String superName,
              String[] interfaces) {
            header.version = version;
            header.access = access;
            header.name = className;
            header.superName = superName;
            header.interfaces =
                null == interfaces ? new ArrayList<>() : new ArrayList<>(Arrays.asList(interfaces));
          }

          @Override
          public MethodVisitor visitMethod(
              int access, String methodName, String descriptor, String signature, String[] e) {
            String key = methodName + descriptor;
            return new MethodVisitor(Opcodes.ASM9) {
              @Override
              public void visitMethodInsn(
                  int opcode, String owner, String insnName, String desc, boolean isInterface) {
                if (isTerminal(owner, insnName)) {
                  marked.add(key);
                }
              }
            };
          }
        },
        ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
    if (marked.isEmpty()) {
      return null;
    }

    // pass 2: trees for the marked methods only
    Map<String, MethodNode> trees = new LinkedHashMap<>();
    reader.accept(
        new ClassVisitor(Opcodes.ASM9) {
          @Override
          public MethodVisitor visitMethod(
              int access, String methodName, String descriptor, String signature, String[] e) {
            if (!marked.contains(methodName + descriptor)) {
              return null;
            }
            MethodNode method =
                new MethodNode(Opcodes.ASM9, access, methodName, descriptor, signature, e);
            trees.put(methodName + descriptor, method);
            return method;
          }
        },
        ClassReader.SKIP_FRAMES);

    Map<String, MethodNode> rewritten = new HashMap<>();
    List<String> fusedSites = new ArrayList<>();
    int fused = 0;
    for (Map.Entry<String, MethodNode> entry : trees.entrySet()) {
      MethodNode method = entry.getValue();
      List<String> sites = new ArrayList<>();
      int count = StreamPipelines.rewrite(header, method, sites);
      if (count == 0) {
        continue;
      }
      MethodNode framed = withFrames(header, method, loader);
      if (null == framed) {
        SKIPPED_FOR_FRAMES.addAndGet(count);
        log.debug(
            "Stream fusion skipped {}.{}: a type for its frames can't be resolved",
            name,
            method.name);
        continue;
      }
      rewritten.put(entry.getKey(), framed);
      fused += count;
      fusedSites.addAll(sites);
    }
    if (fused == 0) {
      return null;
    }

    // untouched methods are copied byte for byte; rewritten ones replace their originals
    ClassWriter writer = new ClassWriter(reader, 0);
    reader.accept(
        new ClassVisitor(Opcodes.ASM9, writer) {
          @Override
          public MethodVisitor visitMethod(
              int access, String methodName, String descriptor, String signature, String[] e) {
            MethodNode replacement = rewritten.get(methodName + descriptor);
            if (null == replacement) {
              return super.visitMethod(access, methodName, descriptor, signature, e);
            }
            replacement.accept(writer);
            return null;
          }
        },
        0);
    byte[] result = writer.toByteArray();
    FUSED_PIPELINES.addAndGet(fused);
    REWRITTEN_CLASSES.incrementAndGet();
    if (log.isDebugEnabled()) {
      log.debug("Stream fusion rewrote {}: {}", name, fusedSites);
    }
    return result;
  }

  static boolean isTerminal(String owner, String name) {
    return TERMINALS.contains(name)
        && (owner.equals("java/util/stream/Stream")
            || owner.equals("java/util/stream/IntStream")
            || owner.equals("java/util/stream/LongStream"));
  }

  /** Constant-pool walk: is there a method reference to a stream terminal? */
  static boolean referencesTerminal(ClassReader reader) {
    char[] buffer = new char[reader.getMaxStringLength()];
    for (int i = 1, n = reader.getItemCount(); i < n; i++) {
      int offset = reader.getItem(i);
      if (offset == 0) {
        continue; // second slot of a long or double
      }
      int tag = reader.readByte(offset - 1);
      if (tag != 10 && tag != 11) {
        continue; // not a CONSTANT_Methodref or CONSTANT_InterfaceMethodref
      }
      String owner = reader.readClass(offset, buffer);
      if (!owner.startsWith("java/util/stream/")) {
        continue;
      }
      int nameAndType = reader.getItem(reader.readUnsignedShort(offset + 2));
      if (isTerminal(owner, reader.readUTF8(nameAndType, buffer))) {
        return true;
      }
    }
    return false;
  }

  private static boolean isExcluded(String name) {
    for (String prefix : EXCLUDED_PREFIXES) {
      if (name.startsWith(prefix)) {
        return true;
      }
    }
    return false;
  }

  private static boolean contains(byte[] haystack, byte[] needle) {
    outer:
    for (int i = 0, n = haystack.length - needle.length; i <= n; i++) {
      for (int j = 0; j < needle.length; j++) {
        if (haystack[i + j] != needle[j]) {
          continue outer;
        }
      }
      return true;
    }
    return false;
  }

  /** Thrown when a common superclass can't be determined from class files. */
  static final class UnresolvableType extends RuntimeException {
    UnresolvableType(String name) {
      super(name, null, false, false);
    }
  }

  /**
   * Computes frames and maxs for one rewritten method, in a temporary class holding only that
   * method; null if a needed type can't be resolved.
   */
  static MethodNode withFrames(ClassNode header, MethodNode method, ClassLoader loader) {
    ClassNode temporary = new ClassNode();
    temporary.version = header.version;
    temporary.access = header.access;
    temporary.name = header.name;
    temporary.superName = header.superName;
    temporary.interfaces = header.interfaces;
    temporary.methods.add(method);
    ClassWriter writer = new StrictFrameWriter(loader);
    try {
      temporary.accept(writer);
    } catch (UnresolvableType e) {
      return null;
    }
    ClassNode back = new ClassNode();
    new ClassReader(writer.toByteArray()).accept(back, 0);
    return back.methods.get(0);
  }

  /** Resolves common superclasses from class-file resources: never loads classes, never guesses. */
  static final class StrictFrameWriter extends ClassWriter {
    private final ClassLoader loader;

    StrictFrameWriter(ClassLoader loader) {
      super(COMPUTE_FRAMES);
      this.loader = loader;
    }

    @Override
    protected String getCommonSuperClass(String a, String b) {
      // interfaces merge to Object, which is how the JVM's verifier treats them
      if (isInterface(a) || isInterface(b)) {
        return "java/lang/Object";
      }
      Set<String> ancestors = new HashSet<>();
      for (String c = a; null != c; c = superName(c)) {
        ancestors.add(c);
      }
      for (String c = b; null != c; c = superName(c)) {
        if (ancestors.contains(c)) {
          return c;
        }
      }
      return "java/lang/Object";
    }

    private ClassReader read(String name) {
      try (InputStream in = loader.getResourceAsStream(name + ".class")) {
        if (null == in) {
          throw new UnresolvableType(name);
        }
        return new ClassReader(in);
      } catch (IOException e) {
        throw new UnresolvableType(name);
      }
    }

    private String superName(String name) {
      return name.equals("java/lang/Object") ? null : read(name).getSuperName();
    }

    private boolean isInterface(String name) {
      return (read(name).getAccess() & Opcodes.ACC_INTERFACE) != 0;
    }
  }
}
