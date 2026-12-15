package datadog.trace.agent.tooling.jit.stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.environment.JavaVirtualMachine;
import datadog.instrument.classinject.ClassInjector;
import datadog.trace.agent.tooling.jit.stream.runtime.FusedStreams;
import datadog.trace.bootstrap.jit.StreamFusion;
import datadog.trace.util.JDK9ModuleAccess;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Set;
import java.util.TreeSet;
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

  private static final String RUNTIME = "datadog.trace.agent.tooling.jit.stream.runtime.";
  private static final String BOOTSTRAP_SUPPORT = "datadog.trace.bootstrap.jit.";

  /**
   * Enables class injection and opens {@code java.util} and {@code java.util.stream}, the way the
   * agent does at startup.
   */
  @BeforeAll
  static void prepareLikeTheAgent() {
    ClassInjector.enableClassInjection(ByteBuddyAgent.install());
    if (JavaVirtualMachine.isJavaVersionAtLeast(9)) {
      JDK9ModuleAccess.openPackagesToModuleOf(
          ByteBuddyAgent.install(),
          "java.base",
          new String[] {"java.util", "java.util.stream"},
          StreamFusion.class);
    }
  }

  /**
   * Defines the fixture classes itself, transformed; everything else comes from the parent, except
   * the runtime support, which is only found here once the transformer has injected it, as in an
   * application loader that can't see agent classes.
   */
  static final class TransformingClassLoader extends ClassLoader {
    final StreamFusionTransformer transformer;
    final String[] hidden;
    int rewrittenClasses;

    TransformingClassLoader() {
      this(new StreamFusionTransformer.InjectingInstaller(), RUNTIME);
    }

    TransformingClassLoader(StreamFusionTransformer.HelperInstaller installer, String... hidden) {
      super(StreamFusionTransformerTest.class.getClassLoader());
      // test loaders never stop rewriting, so failures in one test don't affect the next
      this.transformer = new StreamFusionTransformer(installer, Integer.MAX_VALUE);
      this.hidden = hidden;
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
      for (String prefix : hidden) {
        if (name.startsWith(prefix)) {
          Class<?> injected = findLoadedClass(name);
          if (injected == null) {
            throw new ClassNotFoundException(name);
          }
          return injected;
        }
      }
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
    long sitesBefore = StreamFusionTransformer.DEFINED_SITES.get();
    TransformingClassLoader loader = new TransformingClassLoader();
    Method run = loader.loadClass(FIXTURES + "Cases").getMethod("run");
    String actual = (String) run.invoke(null);

    assertTrue(loader.rewrittenClasses > 0, "fixtures were rewritten");
    assertTrue(
        StreamFusionTransformer.FUSED_PIPELINES.get() - fusedBefore >= 20, "pipelines were fused");
    assertTrue(
        StreamFusionTransformer.DEFINED_SITES.get() - sitesBefore > 0,
        "site classes were defined before the rewrite");
    assertLinesEqual(expected, actual);
  }

  @Test
  void aLoaderWithoutRuntimeSupportIsNotRewritten() throws Exception {
    String expected = streamfusion.fixtures.Cases.run();
    TransformingClassLoader loader = new TransformingClassLoader(target -> false, RUNTIME);

    String actual = (String) loader.loadClass(FIXTURES + "Cases").getMethod("run").invoke(null);

    assertEquals(0, loader.rewrittenClasses, "nothing is rewritten without the runtime support");
    assertLinesEqual(expected, actual);
  }

  @Test
  void unreachableBootstrapSupportStillBehavesIdentically() throws Exception {
    String expected = streamfusion.fixtures.Cases.run();
    // the injected helper can't see agent-bootstrap: no source is trusted, every site is replayed
    TransformingClassLoader loader =
        new TransformingClassLoader(
            new StreamFusionTransformer.InjectingInstaller(), RUNTIME, BOOTSTRAP_SUPPORT);

    String actual = (String) loader.loadClass(FIXTURES + "Cases").getMethod("run").invoke(null);

    // site classes are still defined; with no trusted source, fused code falls back inside them
    assertTrue(loader.rewrittenClasses > 0, "fixtures were rewritten");
    assertLinesEqual(expected, actual);
  }

  @Test
  void untrustedSourceFirstWithUnreachableBootstrapSupport() throws Exception {
    // the first call into agent-bootstrap comes from a source check, not from linking
    Collection<Integer> head = new TreeSet<>(Arrays.asList(5, 3, 8, 1));
    Collection<Integer> wrapper = Collections.unmodifiableList(new ArrayList<>(head));
    Method original =
        streamfusion.fixtures.Cases.class.getDeclaredMethod("filterMapToList", Collection.class);
    original.setAccessible(true);
    for (Collection<Integer> source : Arrays.asList(head, wrapper)) {
      Object expected = original.invoke(null, source);
      TransformingClassLoader loader =
          new TransformingClassLoader(
              new StreamFusionTransformer.InjectingInstaller(), RUNTIME, BOOTSTRAP_SUPPORT);
      Method pipeline =
          loader
              .loadClass(FIXTURES + "Cases")
              .getDeclaredMethod("filterMapToList", Collection.class);
      pipeline.setAccessible(true);

      assertEquals(expected, pipeline.invoke(null, source), source.getClass().getName());
      assertTrue(loader.rewrittenClasses > 0, "fixtures were rewritten");
    }
  }

  @Test
  void classesWhoseSiteClassesCantBeDefinedAreLeftUnchanged() throws Exception {
    String expected = streamfusion.fixtures.Cases.run();
    StreamFusionTransformer.failSiteDefinesForTesting = true;
    try {
      TransformingClassLoader loader = new TransformingClassLoader();

      String actual = (String) loader.loadClass(FIXTURES + "Cases").getMethod("run").invoke(null);

      // nothing can fail to link later: a class whose site classes can't be defined isn't rewritten
      assertEquals(0, loader.rewrittenClasses, "no class was rewritten");
      assertLinesEqual(expected, actual);
    } finally {
      StreamFusionTransformer.failSiteDefinesForTesting = false;
    }
  }

  @Test
  void rewritingStopsOnceTooManySitesFailedToLink() throws Exception {
    StreamFusionTransformer transformer =
        new StreamFusionTransformer(
            new StreamFusionTransformer.InjectingInstaller(), StreamFusion.failedLinks());
    TransformingClassLoader loader = new TransformingClassLoader();
    byte[] bytes = loader.read(FIXTURES + "Cases");

    assertEquals(
        null, transformer.transform(loader, "streamfusion/fixtures/Cases", null, null, bytes));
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
  void rewrittenCallsAreStaticCallsIntoDefinedSiteClasses() throws Exception {
    TransformingClassLoader loader = new TransformingClassLoader();
    byte[] bytes = loader.read(FIXTURES + "Cases");
    byte[] rewritten =
        loader.transformer.transform(loader, "streamfusion/fixtures/Cases", null, null, bytes);
    assertTrue(rewritten != null, "fixture was rewritten");

    int[] indy = {0};
    java.util.List<String> siteCalls = new ArrayList<>();
    new org.objectweb.asm.ClassReader(rewritten)
        .accept(
            new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9) {
              @Override
              public org.objectweb.asm.MethodVisitor visitMethod(
                  int access, String name, String desc, String signature, String[] exceptions) {
                return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9) {
                  @Override
                  public void visitInvokeDynamicInsn(
                      String n, String d, org.objectweb.asm.Handle bsm, Object... args) {
                    if (bsm.getOwner().contains("FusedStreams")) {
                      indy[0]++;
                    }
                  }

                  @Override
                  public void visitMethodInsn(
                      int opcode, String owner, String n, String d, boolean itf) {
                    if (owner.contains(StreamFusionTransformer.SITE_MARKER)) {
                      siteCalls.add(owner);
                      // the site class must already exist in the loader before the rewrite is used
                      try {
                        Class.forName(owner.replace('/', '.'), false, loader);
                      } catch (ClassNotFoundException e) {
                        throw new AssertionError("site class not defined: " + owner, e);
                      }
                    }
                  }
                };
              }
            },
            0);

    assertEquals(0, indy[0], "no invokedynamic into the fusion runtime");
    assertTrue(!siteCalls.isEmpty(), "fused terminals call their site classes");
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
      assertSame(trusted, FusedStreams.source(trusted), trusted.getClass().getName());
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
      assertSame(wrapper, FusedStreams.source(wrapper), wrapper.getClass().getName());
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
          FusedStreams.source(other) instanceof FusedStreams.Headed, other.getClass().getName());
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
          FusedStreams.source(other) instanceof FusedStreams.Fallback, other.getClass().getName());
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
