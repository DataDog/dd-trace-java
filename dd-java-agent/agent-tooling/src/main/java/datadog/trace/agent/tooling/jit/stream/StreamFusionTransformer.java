package datadog.trace.agent.tooling.jit.stream;

import static datadog.trace.agent.tooling.bytebuddy.csi.ConstantPool.CONSTANT_INTERFACE_METHODREF_TAG;
import static datadog.trace.agent.tooling.bytebuddy.csi.ConstantPool.CONSTANT_METHODREF_TAG;

import datadog.instrument.classinject.ClassInjector;
import datadog.trace.agent.tooling.bytebuddy.matcher.ConstantPoolSieve;
import datadog.trace.agent.tooling.jit.stream.StreamShape.Terminal;
import datadog.trace.agent.tooling.jit.stream.runtime.FusedStreams;
import datadog.trace.bootstrap.jit.StreamFusion;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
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
 * invokedynamic} linked to a class generated for that call site. The code they call, {@link
 * FusedStreams}, is injected into the class's own loader first; a class is only rewritten if that
 * succeeded, so rewritten code never refers to a class its loader can't find.
 *
 * <p>Only methods that call a stream terminal are parsed and analyzed; all other methods are copied
 * byte for byte. Frames are recomputed only for rewritten methods, and a method is left unchanged
 * if a type needed for its frames can't be resolved from class files.
 */
public final class StreamFusionTransformer implements ClassFileTransformer {
  private static final Logger log = LoggerFactory.getLogger(StreamFusionTransformer.class);

  private static final AtomicInteger SITE_IDS = new AtomicInteger();

  /** Once this many sites have failed to link, no further classes are rewritten. */
  static final int MAX_FAILED_LINKS = 16;

  /** Puts the runtime support into a class loader. Returns false if it couldn't. */
  interface HelperInstaller {
    boolean install(ClassLoader loader);
  }

  private final HelperInstaller installer;
  private final int maxFailedLinks;

  /** Whether each class loader has the runtime support, so a failure isn't retried. */
  private final Map<ClassLoader, Boolean> installed = new WeakHashMap<>();

  public StreamFusionTransformer() {
    this(new InjectingInstaller(), MAX_FAILED_LINKS);
  }

  StreamFusionTransformer(HelperInstaller installer, int maxFailedLinks) {
    this.installer = installer;
    this.maxFailedLinks = maxFailedLinks;
  }

  static final AtomicLong FUSED_PIPELINES = new AtomicLong();

  /** Site classes defined and initialized ahead of a rewrite. */
  static final AtomicLong DEFINED_SITES = new AtomicLong();

  /**
   * Fault injection for tests: when set, site classes can't be defined, so nothing is rewritten.
   */
  static volatile boolean failSiteDefinesForTesting;

  /**
   * Looks for the stream types and terminal method names in a class's constant pool. A class can
   * call a stream terminal only if both its owner and its name are there, so a class missing either
   * is rejected without parsing it.
   */
  private static final ConstantPoolSieve SIEVE;

  private static final int[] OWNER_IDS;
  private static final int[] TERMINAL_NAME_IDS;

  static {
    Set<String> owners = new HashSet<>();
    Set<String> names = new HashSet<>();
    for (Terminal terminal : Terminal.values()) {
      owners.add(terminal.in.owner);
      names.add(terminal.name);
    }
    Set<String> needles = new HashSet<>(owners);
    needles.addAll(names);
    SIEVE = new ConstantPoolSieve(needles);
    OWNER_IDS = idsOf(owners);
    TERMINAL_NAME_IDS = idsOf(names);
  }

  private static final String[] EXCLUDED_PREFIXES = {
    "java/", "jdk/", "sun/", "com/sun/", "datadog/", "com/datadog/", "net/bytebuddy/"
  };

  /**
   * Part of every generated site class name ({@code <caller>$$DDStreamFuse$<id>}). Site classes are
   * never rewritten by this transformer, and {@code GlobalIgnoresMatcher} keeps every other
   * instrumentation off them, so they expose nothing the JDK code they replace wouldn't.
   */
  public static final String SITE_MARKER = "$$DDStreamFuse$";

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
    if (name == null
        || loader == null
        || classBeingRedefined != null
        || isExcluded(name)
        || name.contains(SITE_MARKER)) {
      return null; // never rewrite the site classes this transformer generates
    }
    if (!mayCallTerminal(bytes)) {
      return null; // cheap pre-check before parsing the class
    }
    if (StreamFusion.failedLinks() >= maxFailedLinks) {
      return null; // linking keeps failing in this JVM: stop rewriting
    }
    try {
      return rewrite(loader, protectionDomain, name, bytes);
    } catch (Throwable e) {
      log.debug("Stream fusion skipped {} after an unexpected failure", name, e);
      return null;
    }
  }

  byte[] rewrite(ClassLoader loader, String name, byte[] bytes) {
    return rewrite(loader, null, name, bytes);
  }

  byte[] rewrite(ClassLoader loader, ProtectionDomain protectionDomain, String name, byte[] bytes) {
    ClassReader reader = new ClassReader(bytes);
    if (reader.readUnsignedShort(6) < 51) {
      return null; // invokedynamic needs class file version 51 or later
    }
    if (!referencesTerminal(reader)) {
      return null;
    }

    // pass 1 (streaming): which methods call both a fusable source and a stream terminal? only
    // those
    // get a tree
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
                interfaces == null ? new ArrayList<>() : new ArrayList<>(Arrays.asList(interfaces));
          }

          @Override
          public MethodVisitor visitMethod(
              int access, String methodName, String descriptor, String signature, String[] e) {
            String key = methodName + descriptor;
            return new MethodVisitor(Opcodes.ASM9) {
              boolean source;
              boolean terminal;

              @Override
              public void visitMethodInsn(
                  int opcode, String owner, String insnName, String desc, boolean isInterface) {
                terminal |= isTerminal(owner, insnName);
                source |=
                    StreamPipelines.isCollectionStream(opcode, owner, insnName, desc)
                        || StreamPipelines.isStringChars(owner, insnName, desc);
              }

              @Override
              public void visitEnd() {
                if (source && terminal) {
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
    Map<String, MethodNode> trees = new HashMap<>();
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
    FrameTypes types = new FrameTypes(loader);
    List<StreamPipelines.PendingSite> pending = new ArrayList<>();
    List<String> fusedSites = new ArrayList<>();
    int fused = 0;
    for (Map.Entry<String, MethodNode> entry : trees.entrySet()) {
      MethodNode method = entry.getValue();
      List<String> sites = new ArrayList<>();
      List<StreamPipelines.PendingSite> methodSites = new ArrayList<>();
      int count = StreamPipelines.rewrite(header, method, sites, methodSites);
      if (count == 0) {
        continue;
      }
      MethodNode framed = withFrames(header, method, types);
      if (framed == null) {
        log.debug(
            "Stream fusion skipped {}.{}: a type for its frames can't be resolved",
            name,
            method.name);
        continue;
      }
      rewritten.put(entry.getKey(), framed);
      pending.addAll(methodSites);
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
            if (replacement == null) {
              return super.visitMethod(access, methodName, descriptor, signature, e);
            }
            replacement.accept(writer);
            return null;
          }
        },
        0);
    byte[] result = writer.toByteArray();
    if (!hasRuntimeSupport(loader)) {
      return null; // without the helper in this loader, rewritten code couldn't link
    }
    if (!defineSites(loader, protectionDomain, pending, name)) {
      return null; // a site class couldn't be defined: keep the class as it was
    }
    FUSED_PIPELINES.addAndGet(fused);
    if (log.isDebugEnabled()) {
      log.debug("Stream fusion rewrote {}: {}", name, fusedSites);
    }
    return result;
  }

  /**
   * Defines and initializes the classes generated for a class's call sites, in that class's loader
   * and protection domain, before its rewrite is used. The rewritten calls are plain static calls
   * into these classes, so once they exist nothing can fail to link later. If any can't be defined
   * or initialized, returns false and the class is left as it was. A site class that was defined
   * before a later one failed is unused, which is harmless.
   */
  private static boolean defineSites(
      ClassLoader loader,
      ProtectionDomain protectionDomain,
      List<StreamPipelines.PendingSite> pending,
      String className) {
    try {
      if (failSiteDefinesForTesting) {
        throw new IllegalStateException("site class definition disabled for testing");
      }
      Map<String, byte[]> classes = new HashMap<>();
      for (StreamPipelines.PendingSite site : pending) {
        classes.put(site.binaryName, site.bytes);
      }
      List<Class<?>> defined =
          protectionDomain != null && protectionDomain.getClassLoader() == loader
              ? ClassInjector.injectClasses(classes, protectionDomain)
              : ClassInjector.injectClasses(classes, loader);
      for (Class<?> site : defined) {
        Class.forName(site.getName(), true, loader); // verify, link and initialize now
      }
      DEFINED_SITES.addAndGet(defined.size());
      return defined.size() == classes.size();
    } catch (Throwable e) {
      log.debug("Stream fusion skipped {}: its site classes couldn't be defined", className, e);
      return false;
    }
  }

  /**
   * Installs the runtime support in {@code loader} the first time it's needed. The install runs
   * outside the lock: it takes the target loader's own locks, and a thread holding one of those may
   * be waiting to transform. Two threads installing at once is harmless, since an already injected
   * class is returned as it is.
   */
  private boolean hasRuntimeSupport(ClassLoader loader) {
    Boolean known;
    synchronized (installed) {
      known = installed.get(loader);
    }
    if (known != null) {
      return known;
    }
    boolean ok = installer.install(loader);
    synchronized (installed) {
      Boolean racing = installed.get(loader);
      if (racing == null || (ok && !racing)) {
        installed.put(loader, ok);
      }
    }
    return ok;
  }

  /**
   * Injects {@link FusedStreams} and its nested classes into the loader, as instrumentation helpers
   * are injected, and initializes it there, so its initialization can't fail later in rewritten
   * code.
   */
  static final class InjectingInstaller implements HelperInstaller {
    @Override
    public boolean install(ClassLoader loader) {
      try {
        Map<String, byte[]> classes = new HashMap<>();
        ClassLoader own = StreamFusionTransformer.class.getClassLoader();
        for (String name : FusedStreams.CLASS_NAMES) {
          classes.put(name, read(own, name));
        }
        for (Class<?> injected : ClassInjector.injectClasses(classes, loader)) {
          if (injected.getName().equals(FusedStreams.class.getName())) {
            injected.getMethod("initialize").invoke(null);
          }
        }
        return true;
      } catch (Throwable e) {
        log.debug("Stream fusion disabled for {}: can't inject its runtime support", loader, e);
        return false;
      }
    }

    private static byte[] read(ClassLoader loader, String name) throws IOException {
      try (InputStream in = loader.getResourceAsStream(name.replace('.', '/') + ".class")) {
        if (in == null) {
          throw new IOException("missing class file for " + name);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        for (int n; (n = in.read(buffer)) > 0; ) {
          out.write(buffer, 0, n);
        }
        return out.toByteArray();
      }
    }
  }

  static boolean isTerminal(String owner, String name) {
    for (Terminal terminal : Terminal.values()) {
      if (terminal.name.equals(name) && terminal.in.owner.equals(owner)) {
        return true;
      }
    }
    return false;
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
      if (tag != CONSTANT_METHODREF_TAG && tag != CONSTANT_INTERFACE_METHODREF_TAG) {
        continue;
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

  /**
   * One-sided pre-check: {@code false} only if the class can't reference a stream terminal. A class
   * file the sieve can't walk is passed on to the full parse.
   */
  static boolean mayCallTerminal(byte[] bytes) {
    BitSet present = new BitSet(SIEVE.size());
    if (!SIEVE.scan(bytes, present)) {
      return true;
    }
    return anyPresent(present, OWNER_IDS) && anyPresent(present, TERMINAL_NAME_IDS);
  }

  private static boolean anyPresent(BitSet present, int[] ids) {
    for (int id : ids) {
      if (present.get(id)) {
        return true;
      }
    }
    return false;
  }

  private static int[] idsOf(Set<String> needles) {
    int[] ids = new int[needles.size()];
    int i = 0;
    for (String needle : needles) {
      ids[i++] = SIEVE.id(needle);
    }
    return ids;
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
  static MethodNode withFrames(ClassNode header, MethodNode method, FrameTypes types) {
    ClassNode temporary = new ClassNode();
    temporary.version = header.version;
    temporary.access = header.access;
    temporary.name = header.name;
    temporary.superName = header.superName;
    temporary.interfaces = header.interfaces;
    temporary.methods.add(method);
    ClassWriter writer = new StrictFrameWriter(types);
    try {
      temporary.accept(writer);
    } catch (UnresolvableType e) {
      return null;
    }
    ClassNode back = new ClassNode();
    new ClassReader(writer.toByteArray()).accept(back, 0);
    return back.methods.get(0);
  }

  /** Computes frames, resolving common superclasses through {@link FrameTypes}. */
  static final class StrictFrameWriter extends ClassWriter {
    private final FrameTypes types;

    StrictFrameWriter(FrameTypes types) {
      super(COMPUTE_FRAMES);
      this.types = types;
    }

    @Override
    protected String getCommonSuperClass(String a, String b) {
      // interfaces merge to Object, which is how the JVM's verifier treats them
      if (types.isInterface(a) || types.isInterface(b)) {
        return "java/lang/Object";
      }
      Set<String> ancestors = new HashSet<>();
      for (String c = a; c != null; c = types.superName(c)) {
        ancestors.add(c);
      }
      for (String c = b; c != null; c = types.superName(c)) {
        if (ancestors.contains(c)) {
          return c;
        }
      }
      return "java/lang/Object";
    }
  }

  /**
   * Super names and access flags read from class-file resources, shared by every rewritten method
   * of one class so each class file is read at most once: never loads classes, never guesses.
   */
  static final class FrameTypes {
    private final ClassLoader loader;
    private final Map<String, String> superNames = new HashMap<>();
    private final Map<String, Integer> accessFlags = new HashMap<>();

    FrameTypes(ClassLoader loader) {
      this.loader = loader;
    }

    private void read(String name) {
      if (accessFlags.containsKey(name)) {
        return;
      }
      try (InputStream in = loader.getResourceAsStream(name + ".class")) {
        if (in == null) {
          throw new UnresolvableType(name);
        }
        ClassReader reader = new ClassReader(in);
        superNames.put(name, reader.getSuperName());
        accessFlags.put(name, reader.getAccess());
      } catch (IOException e) {
        throw new UnresolvableType(name);
      }
    }

    String superName(String name) {
      if (name.equals("java/lang/Object")) {
        return null;
      }
      read(name);
      return superNames.get(name);
    }

    boolean isInterface(String name) {
      read(name);
      return (accessFlags.get(name) & Opcodes.ACC_INTERFACE) != 0;
    }
  }
}
