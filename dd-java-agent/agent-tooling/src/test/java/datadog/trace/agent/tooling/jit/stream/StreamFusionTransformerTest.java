package datadog.trace.agent.tooling.jit.stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.environment.JavaVirtualMachine;
import datadog.trace.bootstrap.jit.StreamFusion;
import datadog.trace.util.JDK9ModuleAccess;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.Set;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Runs the equivalence fixtures untransformed and transformed by {@link StreamFusionTransformer},
 * and requires every observable to be identical: results, exception types and messages, side
 * effects, and the final state of each source.
 */
class StreamFusionTransformerTest {
  private static final String FIXTURES = "streamfusion.fixtures.";

  /** Opens {@code java.util} and {@code java.util.stream} the way the agent does. */
  @BeforeAll
  static void openJavaUtil() {
    if (JavaVirtualMachine.isJavaVersionAtLeast(9)) {
      JDK9ModuleAccess.openPackagesToModuleOf(
          ByteBuddyAgent.install(),
          "java.base",
          new String[] {"java.util", "java.util.stream"},
          StreamFusion.class);
    }
  }

  /** Defines the fixture classes itself, transformed; everything else comes from the parent. */
  static final class TransformingClassLoader extends ClassLoader {
    final StreamFusionTransformer transformer = new StreamFusionTransformer();
    int rewrittenClasses;

    TransformingClassLoader() {
      super(StreamFusionTransformerTest.class.getClassLoader());
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
      if (!name.startsWith(FIXTURES)) {
        return super.loadClass(name, resolve);
      }
      synchronized (getClassLoadingLock(name)) {
        Class<?> loaded = findLoadedClass(name);
        if (loaded == null) {
          byte[] original = read(name);
          byte[] transformed =
              transformer.transform(this, name.replace('.', '/'), null, null, original);
          if (transformed != null) {
            rewrittenClasses++;
          }
          byte[] bytes = transformed != null ? transformed : original;
          loaded = defineClass(name, bytes, 0, bytes.length);
        }
        if (resolve) {
          resolveClass(loaded);
        }
        return loaded;
      }
    }

    private byte[] read(String name) throws ClassNotFoundException {
      try (InputStream in = getParent().getResourceAsStream(name.replace('.', '/') + ".class")) {
        if (in == null) {
          throw new ClassNotFoundException(name);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        for (int n; (n = in.read(buffer)) > 0; ) {
          out.write(buffer, 0, n);
        }
        return out.toByteArray();
      } catch (IOException e) {
        throw new ClassNotFoundException(name, e);
      }
    }
  }

  @Test
  void fusedPipelinesBehaveIdentically() throws Exception {
    String expected = streamfusion.fixtures.Cases.run();

    long fusedBefore = StreamFusionTransformer.FUSED_PIPELINES.get();
    TransformingClassLoader loader = new TransformingClassLoader();
    Method run = loader.loadClass(FIXTURES + "Cases").getMethod("run");
    String actual = (String) run.invoke(null);

    assertTrue(loader.rewrittenClasses > 0, "fixtures were rewritten");
    assertTrue(
        StreamFusionTransformer.FUSED_PIPELINES.get() - fusedBefore >= 20, "pipelines were fused");
    assertTrue(StreamFusion.definedSites() > 0, "fused sites were linked and ran");
    assertLinesEqual(expected, actual);
  }

  @Test
  void fusedPipelinesStayIdenticalOnceCompiled() throws Exception {
    TransformingClassLoader loader = new TransformingClassLoader();
    Method run = loader.loadClass(FIXTURES + "Cases").getMethod("run");
    String first = withoutNullPointerMessages((String) run.invoke(null));
    for (int rep = 1; rep < 200; rep++) {
      // fast-throw can drop implicit NullPointerException messages once code is compiled, in the
      // original as well as the fused code, so messages are only compared in the first run
      assertEquals(first, withoutNullPointerMessages((String) run.invoke(null)), "rep " + rep);
    }
  }

  @Test
  void racingFirstCallsLinkOnce() throws Exception {
    @SuppressWarnings("unchecked")
    Set<String> expected = streamfusion.fixtures.ConcurrentLink.run();
    for (int round = 0; round < 5; round++) {
      TransformingClassLoader loader = new TransformingClassLoader();
      Method run = loader.loadClass(FIXTURES + "ConcurrentLink").getMethod("run");
      assertEquals(expected, run.invoke(null), "round " + round);
      assertTrue(loader.rewrittenClasses > 0, "fixture was rewritten");
    }
  }

  @Test
  void generatedSiteClassesAreNeverRewritten() throws Exception {
    TransformingClassLoader loader = new TransformingClassLoader();
    byte[] bytes = loader.read(FIXTURES + "Cases");
    String siteName = "streamfusion/fixtures/Cases" + StreamFusionTransformer.SITE_MARKER + "1";
    assertEquals(null, loader.transformer.transform(loader, siteName, null, null, bytes));
  }

  @Test
  void collectorFactoriesTakingFunctionsAreFused() throws Exception {
    String name = FIXTURES + "Cases";
    TransformingClassLoader loader = new TransformingClassLoader();
    byte[] original = loader.read(name);
    byte[] transformed =
        loader.transformer.transform(loader, name.replace('.', '/'), null, null, original);
    assertTrue(factoryCalls(original) > 0, "fixtures call groupingBy/toMap");
    // when fused, the factory call is removed and the fused call takes its functions; collectors
    // over String.chars() are left unfused on purpose
    assertEquals(0, factoryCalls(transformed), "every groupingBy/toMap pipeline was fused");
    assertEquals(2, charsFactoryCalls(transformed), "chars collectors were left unfused");
  }

  private static int factoryCalls(byte[] bytes) {
    return factoryCalls(bytes, false);
  }

  private static int charsFactoryCalls(byte[] bytes) {
    return factoryCalls(bytes, true);
  }

  /** Collector factory calls in the {@code chars*} fixture methods, or in all the others. */
  private static int factoryCalls(byte[] bytes, boolean inCharsMethods) {
    int[] count = {0};
    new org.objectweb.asm.ClassReader(bytes)
        .accept(
            new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9) {
              @Override
              public org.objectweb.asm.MethodVisitor visitMethod(
                  int access, String n, String d, String sig, String[] exceptions) {
                if (n.startsWith("chars") != inCharsMethods) {
                  return null;
                }
                return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9) {
                  @Override
                  public void visitMethodInsn(
                      int opcode, String owner, String mn, String md, boolean itf) {
                    if (owner.equals("java/util/stream/Collectors")
                        && (mn.equals("groupingBy") || mn.equals("toMap"))) {
                      count[0]++;
                    }
                  }
                };
              }
            },
            0);
    return count[0];
  }

  @Test
  void trustedSourcesAreFusedNotWrapped() {
    java.util.Map<Integer, Integer> hash = new java.util.HashMap<>();
    java.util.Map<Integer, Integer> linked = new java.util.LinkedHashMap<>();
    hash.put(1, 1);
    linked.put(1, 1);
    for (java.util.Collection<?> trusted :
        java.util.Arrays.<java.util.Collection<?>>asList(
            new java.util.ArrayList<>(),
            new java.util.LinkedList<>(),
            new java.util.HashSet<>(),
            new java.util.LinkedHashSet<>(),
            java.util.Arrays.asList(1, 2),
            hash.keySet(),
            hash.values(),
            hash.entrySet(),
            linked.keySet(),
            linked.values(),
            linked.entrySet())) {
      assertSame(trusted, StreamFusion.source(trusted), trusted.getClass().getName());
    }
    // an unmodifiable wrapper is as trusted as the collection it wraps
    java.util.List<Integer> list = new java.util.ArrayList<>();
    for (java.util.Collection<?> wrapper :
        java.util.Arrays.<java.util.Collection<?>>asList(
            java.util.Collections.unmodifiableList(list),
            java.util.Collections.unmodifiableCollection(list),
            java.util.Collections.unmodifiableSet(new java.util.HashSet<>()),
            java.util.Collections.unmodifiableMap(hash).values(),
            java.util.Collections.unmodifiableMap(hash).keySet(),
            new WrapperOfWrapper<>(java.util.Collections.unmodifiableList(list)).wrapper)) {
      assertSame(wrapper, StreamFusion.source(wrapper), wrapper.getClass().getName());
    }
    // any other collection is fused over the head its own stream() returned (called in source())
    for (java.util.Collection<?> other :
        java.util.Arrays.<java.util.Collection<?>>asList(
            new java.util.ArrayList<Integer>() {},
            java.util.Collections.unmodifiableList(new java.util.ArrayList<Integer>() {}),
            java.util.Collections.synchronizedList(list),
            java.util.Collections.unmodifiableMap(hash).entrySet(),
            new java.util.TreeSet<Integer>())) {
      assertTrue(
          StreamFusion.source(other) instanceof StreamFusion.Headed, other.getClass().getName());
    }
    // ...unless that stream is parallel or already has operations: then the real stream runs
    for (java.util.Collection<?> other :
        java.util.Arrays.<java.util.Collection<?>>asList(
            new java.util.ArrayList<Integer>() {
              @Override
              public java.util.stream.Stream<Integer> stream() {
                return super.stream().parallel();
              }
            },
            new java.util.ArrayList<Integer>() {
              @Override
              public java.util.stream.Stream<Integer> stream() {
                return super.stream().map(x -> x);
              }
            })) {
      assertTrue(
          StreamFusion.source(other) instanceof StreamFusion.Fallback, other.getClass().getName());
    }
  }

  /** Nests two unmodifiable wrappers: a collection wrapper around a list wrapper. */
  static final class WrapperOfWrapper<E> {
    final java.util.Collection<E> wrapper;

    WrapperOfWrapper(java.util.Collection<E> inner) {
      // newer JDKs return an existing wrapper of exactly this class as is, but a list wrapper is
      // wrapped again
      this.wrapper = java.util.Collections.unmodifiableCollection(inner);
    }
  }

  private static String withoutNullPointerMessages(String output) {
    return output.replaceAll("NullPointerException: [^\\n]*? log=", "NullPointerException log=");
  }

  private static void assertLinesEqual(String expected, String actual) {
    String[] e = expected.split("\n");
    String[] a = actual.split("\n");
    for (int i = 0; i < Math.min(e.length, a.length); i++) {
      assertEquals(e[i], a[i]);
    }
    assertEquals(e.length, a.length, "number of cases");
  }
}
