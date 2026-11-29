package datadog.trace.civisibility.coverage.probe;

import static java.util.Arrays.asList;
import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.api.civisibility.coverage.InstrumentedClass;
import datadog.trace.api.civisibility.coverage.ProbeCatchUp;
import datadog.trace.api.civisibility.coverage.ProbeRecorder;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Classes that load while a transformer runs get line probes once a thread next enters a probed
 * class for the first time outside every transformer. A stand-in for the tracer's helper injection
 * loads a helper, and with it the helper's supertypes, inside its transform of a trigger class,
 * where the JDK runs no transformer of the same agent, as it does inside the tracer's transforms.
 */
class ProbeCatchUpForkedTest {

  private static final String PACKAGE =
      "datadog.trace.civisibility.coverage.probe.fixtures.catchup.";
  private static final String TRIGGER = PACKAGE + "Trigger";
  private static final String HELPER = PACKAGE + "Helper";
  private static final String HELPER_BASE = PACKAGE + "HelperBase";
  private static final String HELPER_INTERFACE = PACKAGE + "HelperInterface";
  private static final String PLAIN_INTERFACE = PACKAGE + "PlainInterface";
  private static final String PROBED_BASE = PACKAGE + "ProbedBase";
  private static final String PROBED_HELPER = PACKAGE + "ProbedHelper";
  private static final String PLAIN_HELPER = PACKAGE + "PlainHelper";
  private static final String EAGER_HELPER_CALLEE = PACKAGE + "EagerHelperCallee";
  private static final String EXCLUDED_PACKAGE = PACKAGE + "excluded.";

  /** What the stand-in for an integration adds to the result of {@code ProbedBase.probed}. */
  private static final int INTEGRATION_ADDS = 100;

  /** The source files of the supertypes that get probes late. */
  private static final List<String> CAUGHT_UP_SOURCES =
      asList(sourcePath(HELPER_BASE), sourcePath(HELPER_INTERFACE));

  /** The classes that the transformer asked to retransform, by request. */
  private static final List<List<String>> RETRANSFORMED = new CopyOnWriteArrayList<>();

  /** Runs inside the stand-in's transform of the trigger class, if set. */
  private static volatile ThrowingRunnable insideTransform;

  /** Runs inside the integration stand-in's retransform of {@code ProbedBase}, if set. */
  private static volatile ThrowingRunnable insideRetransform;

  private static final List<Throwable> FAILURES = new CopyOnWriteArrayList<>();

  /** The lines that the helper's supertypes run, reported by reference instrumentation. */
  private static Map<String, BitSet> referenceLines;

  private static Instrumentation instrumentation;
  private static ProbeClassTransformer probes;

  @BeforeAll
  static void setUp() throws Exception {
    referenceLines = referenceLinesOfTheHelper();
    instrumentation = ByteBuddyAgent.install();
    probes =
        new ProbeClassTransformer(name ->
            name.startsWith(internalName(PACKAGE))
                && !name.startsWith(internalName(EXCLUDED_PACKAGE)));
    // as in the tracer: probes first, then a transformer that defines helpers inside its transform,
    // and the integrations, which retransforms reach before the catch-up
    instrumentation.addTransformer(probes);
    instrumentation.addTransformer(new HelperInjection());
    instrumentation.addTransformer(new IntegrationStandIn(), true);
    ProbeCatchUpTransformer.install(recordingRetransforms(instrumentation), probes);
  }

  @BeforeEach
  void reset() {
    RETRANSFORMED.clear();
    FAILURES.clear();
    insideTransform = null;
    insideRetransform = null;
  }

  @Test
  void supertypesThatLoadInsideATransformGetProbesAtTheNextFirstEntryIntoAClass() throws Exception {
    ClassLoader loader = fixtureLoader();
    List<Set<String>> probedInside = new ArrayList<>();
    insideTransform =
        () -> {
          inject(loader, HELPER);
          probedInside.add(probedClasses(loader));
        };

    Class.forName(TRIGGER, true, loader);

    assertEquals(emptyList(), FAILURES);
    assertEquals(singletonList(names(TRIGGER)), probedInside, "probes before the catch-up");
    assertEquals(emptyList(), RETRANSFORMED, "a retransform before any probed method entry");

    runTrigger(loader);

    assertEquals(
        singletonList(names(HELPER_BASE, HELPER_INTERFACE)),
        sortedRequests(),
        "the queued supertypes: neither the helper, nor boot classes, nor excluded ones, nor an"
            + " interface without code");
    assertEquals(
        names(TRIGGER, HELPER_BASE, HELPER_INTERFACE),
        probedClasses(loader),
        "an interface without code gets no probes");
    assertEquals(referenceLinesOf(CAUGHT_UP_SOURCES), linesOfTheHelper(loader));

    // the helpers of a second injection share the supertypes, which are queued once only
    inject(loader, HELPER);
    runTrigger(loader);
    assertEquals(1, sortedRequests().size(), "requests to retransform queued classes");
  }

  @Test
  void queuedClassesThatGotProbesWhenTheyLoadedAreNotRetransformed() throws Exception {
    ClassLoader loader = fixtureLoader();
    Class.forName(PROBED_BASE, false, loader);
    assertEquals(names(PROBED_BASE), probedClasses(loader));
    insideTransform = () -> inject(loader, PROBED_HELPER);

    Class.forName(TRIGGER, true, loader);
    runTrigger(loader);

    assertEquals(emptyList(), FAILURES);
    assertEquals(emptyList(), RETRANSFORMED);
    assertEquals(1, registrations(loader, PROBED_BASE), "the class got a second set of probes");
  }

  @Test
  void classFilesThatCallTheRecorderHaveProbes() throws Exception {
    byte[] source = classFile(PROBED_BASE);

    assertFalse(ProbeCatchUpTransformer.hasProbes(source));
    assertTrue(
        ProbeCatchUpTransformer.hasProbes(ProbeClassTransformer.instrument(source, true).bytes));
  }

  @Test
  void classesStayQueuedWhenTheRetransformRunsInsideATransform() throws Exception {
    ClassLoader loader = fixtureLoader();
    Method callee = Class.forName(EAGER_HELPER_CALLEE, false, loader).getMethod("run", int.class);
    List<Set<String>> probedInside = new ArrayList<>();
    insideTransform =
        () -> {
          inject(loader, HELPER);
          // the first entry into a class always asks the recorder for arrays
          callee.invoke(null, 1);
          probedInside.add(probedClasses(loader));
        };

    Class.forName(TRIGGER, true, loader);

    assertEquals(emptyList(), FAILURES);
    assertEquals(emptyList(), RETRANSFORMED, "requests inside the transform");
    assertEquals(singletonList(names(TRIGGER, EAGER_HELPER_CALLEE)), probedInside);

    // the next entry outside the transform, once the wait is over, gives the probes
    TimeUnit.NANOSECONDS.sleep(10 * ProbeCatchUpTransformer.FIRST_WAIT_NANOS);
    runTrigger(loader);

    assertEquals(singletonList(names(HELPER_BASE, HELPER_INTERFACE)), sortedRequests());
    assertEquals(
        names(TRIGGER, EAGER_HELPER_CALLEE, HELPER_BASE, HELPER_INTERFACE), probedClasses(loader));
    assertEquals(referenceLinesOf(CAUGHT_UP_SOURCES), linesOfTheHelper(loader));
  }

  @Test
  void aClassThatLoadsInsideATransformGetsItsIntegrationAndProbesOutside() throws Exception {
    ClassLoader loader = fixtureLoader();
    Method callee = Class.forName(EAGER_HELPER_CALLEE, false, loader).getMethod("run", int.class);
    List<Object> helpers = new ArrayList<>();
    insideTransform =
        () -> {
          inject(loader, PROBED_HELPER);
          callee.invoke(null, 1);
          helpers.add(Class.forName(PROBED_HELPER, true, loader).getConstructor().newInstance());
        };

    Class.forName(TRIGGER, true, loader);

    assertEquals(emptyList(), FAILURES);
    assertEquals(emptyList(), RETRANSFORMED, "requests inside the transform");
    assertEquals(4, probed(helpers.get(0)), "the integration's change inside the transform");

    TimeUnit.NANOSECONDS.sleep(10 * ProbeCatchUpTransformer.FIRST_WAIT_NANOS);
    runTrigger(loader);

    assertEquals(singletonList(names(PROBED_BASE)), sortedRequests());
    assertEquals(4 + INTEGRATION_ADDS, probed(helpers.get(0)), "the integration's change");
    assertEquals(names(TRIGGER, EAGER_HELPER_CALLEE, PROBED_BASE), probedClasses(loader));
  }

  @Test
  void probedCodeThatRunsDuringTheCatchUpDoesNotEnterTheRecorderAgain() throws Exception {
    ClassLoader loader = fixtureLoader();
    Method callee = Class.forName(EAGER_HELPER_CALLEE, false, loader).getMethod("run", int.class);
    insideTransform = () -> inject(loader, PROBED_HELPER);
    Class.forName(TRIGGER, true, loader);
    insideRetransform = () -> callee.invoke(null, 1);
    long dropped = ProbeRecorder.getDroppedEntryCount();

    runTrigger(loader);

    assertEquals(emptyList(), FAILURES);
    assertEquals(singletonList(names(PROBED_BASE)), sortedRequests());
    assertEquals(
        1,
        ProbeRecorder.getDroppedEntryCount() - dropped,
        "entries that the recorder turned away while the catch-up ran");
  }

  @Test
  void interfacesWithoutCodeAreNotRetransformed() throws Exception {
    ClassLoader loader = fixtureLoader();
    insideTransform = () -> inject(loader, PLAIN_HELPER);

    Class.forName(TRIGGER, true, loader);
    runTrigger(loader);

    assertEquals(emptyList(), FAILURES);
    assertEquals(emptyList(), RETRANSFORMED);
    assertFalse(ProbeCatchUpTransformer.hasCode(Class.forName(PLAIN_INTERFACE, false, loader)));
    assertTrue(ProbeCatchUpTransformer.hasCode(Class.forName(HELPER_INTERFACE, false, loader)));
  }

  @Test
  void noClassIsQueuedIfTheFirstTransformDoesNotFindTheJdkCallOfTransformers() throws Exception {
    ClassLoader loader = fixtureLoader();
    List<Class<?>> helpers = new ArrayList<>();
    // loaded inside a transform, the helper's supertypes get no probes
    insideTransform = () -> helpers.add(Class.forName(HELPER, false, loader));
    Class.forName(TRIGGER, false, loader);
    ProbeCatchUpTransformer transformer =
        new ProbeCatchUpTransformer(recordingRetransforms(instrumentation), probes);
    // called here rather than by the JDK, the transformer finds no call of transformers
    transformer.transform(loader, internalName(TRIGGER), null, null, new byte[0]);

    transformer.helpersInjected(helpers);
    transformer.insertProbes();

    assertEquals(emptyList(), FAILURES);
    assertEquals(emptyList(), RETRANSFORMED);
  }

  private static int probed(Object helper) throws Exception {
    return (Integer) helper.getClass().getMethod("probed", int.class).invoke(helper, 1);
  }

  /** Stands for the tracer's helper injection, inside its transform of the trigger class. */
  private static final class HelperInjection implements ClassFileTransformer {
    @Override
    public byte[] transform(
        ClassLoader loader,
        String className,
        Class<?> classBeingRedefined,
        ProtectionDomain protectionDomain,
        byte[] source) {
      ThrowingRunnable action = insideTransform;
      if (action != null && internalName(TRIGGER).equals(className)) {
        try {
          action.run();
        } catch (Throwable e) {
          FAILURES.add(e);
        }
      }
      return null;
    }
  }

  /**
   * Stands for one of the tracer's integrations: a retransforming transformer that changes {@code
   * ProbedBase.probed} to add {@link #INTEGRATION_ADDS} to its result.
   */
  private static final class IntegrationStandIn implements ClassFileTransformer {
    @Override
    public byte[] transform(
        ClassLoader loader,
        String className,
        Class<?> classBeingRedefined,
        ProtectionDomain protectionDomain,
        byte[] source) {
      if (!internalName(PROBED_BASE).equals(className)) {
        return null;
      }
      ThrowingRunnable action = insideRetransform;
      if (action != null && classBeingRedefined != null) {
        try {
          action.run();
        } catch (Throwable e) {
          FAILURES.add(e);
        }
      }
      ClassReader reader = new ClassReader(source);
      ClassWriter writer = new ClassWriter(reader, 0);
      reader.accept(
          new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(
                int access, String name, String descriptor, String signature, String[] exceptions) {
              MethodVisitor method =
                  super.visitMethod(access, name, descriptor, signature, exceptions);
              if (!name.equals("probed")) {
                return method;
              }
              return new MethodVisitor(Opcodes.ASM9, method) {
                @Override
                public void visitInsn(int opcode) {
                  if (opcode == Opcodes.IRETURN) {
                    super.visitIntInsn(Opcodes.BIPUSH, INTEGRATION_ADDS);
                    super.visitInsn(Opcodes.IADD);
                  }
                  super.visitInsn(opcode);
                }
              };
            }
          },
          0);
      return writer.toByteArray();
    }
  }

  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  /** Loads a helper with its supertypes, and reports it as the helper injection does. */
  private static void inject(ClassLoader loader, String helper) throws ClassNotFoundException {
    ProbeCatchUp.helpersInjected(singletonList(Class.forName(helper, false, loader)));
  }

  /**
   * Runs a probed method outside any transform. The first entry into its class retransforms the
   * queued classes.
   */
  private static void runTrigger(ClassLoader loader) throws Exception {
    Class.forName(TRIGGER, true, loader).getMethod("run", int.class).invoke(null, 1);
  }

  /** A loader of its own copies of the fixtures, which only transformers give probes. */
  private static ClassLoader fixtureLoader() {
    return new FixtureLoader(source -> source, PACKAGE);
  }

  private static Map<String, BitSet> referenceLinesOfTheHelper() throws Exception {
    ReferenceLines.drain();
    exerciseTheHelper(new FixtureLoader(ReferenceLines::instrument, PACKAGE));
    return ReferenceLines.drain();
  }

  private static Map<String, BitSet> referenceLinesOf(List<String> sources) {
    Map<String, BitSet> lines = new HashMap<>();
    for (String source : sources) {
      BitSet sourceLines = referenceLines.get(source);
      assertTrue(sourceLines != null && !sourceLines.isEmpty(), "no reference lines in " + source);
      lines.put(source, sourceLines);
    }
    return lines;
  }

  /** The lines of the helper's supertypes that a window collects while the helper runs. */
  private static Map<String, BitSet> linesOfTheHelper(ClassLoader loader) throws Exception {
    TestWindow window = new TestWindow();
    Map<String, BitSet> lines;
    try {
      exerciseTheHelper(loader);
    } finally {
      lines = window.closeAndCollect();
    }
    lines.keySet().retainAll(CAUGHT_UP_SOURCES);
    return lines;
  }

  private static void exerciseTheHelper(ClassLoader loader) throws Exception {
    Object helper = Class.forName(HELPER, true, loader).getConstructor().newInstance();
    helper.getClass().getMethod("plain").invoke(helper);
  }

  /** The classes of a loader that have probes, by binary name. */
  private static Set<String> probedClasses(ClassLoader loader) {
    Set<String> names = new TreeSet<>();
    for (int classId = 0; classId < ProbeRecorder.getClassCount(); classId++) {
      InstrumentedClass instrumentedClass = ProbeRecorder.getInstrumentedClass(classId);
      if (instrumentedClass != null && instrumentedClass.loader() == loader) {
        names.add(instrumentedClass.name().replace('/', '.'));
      }
    }
    return names;
  }

  private static int registrations(ClassLoader loader, String className) {
    int count = 0;
    for (int classId = 0; classId < ProbeRecorder.getClassCount(); classId++) {
      InstrumentedClass instrumentedClass = ProbeRecorder.getInstrumentedClass(classId);
      if (instrumentedClass != null
          && instrumentedClass.loader() == loader
          && instrumentedClass.name().equals(internalName(className))) {
        count++;
      }
    }
    return count;
  }

  /** The requests to retransform queued classes, each sorted. */
  private static List<Set<String>> sortedRequests() {
    List<Set<String>> requests = new ArrayList<>();
    for (List<String> request : RETRANSFORMED) {
      requests.add(new TreeSet<>(request));
    }
    return requests;
  }

  private static byte[] classFile(String className) throws Exception {
    try (InputStream in =
        ProbeCatchUpForkedTest.class.getResourceAsStream(
            "/" + internalName(className) + ".class")) {
      ByteArrayOutputStream bytes = new ByteArrayOutputStream();
      byte[] buffer = new byte[4096];
      for (int read = in.read(buffer); read != -1; read = in.read(buffer)) {
        bytes.write(buffer, 0, read);
      }
      return bytes.toByteArray();
    }
  }

  private static Set<String> names(String... names) {
    return new TreeSet<>(asList(names));
  }

  /** Records what the transformer asks to retransform, and passes everything on. */
  private static Instrumentation recordingRetransforms(Instrumentation instrumentation) {
    return (Instrumentation)
        Proxy.newProxyInstance(
            ProbeCatchUpForkedTest.class.getClassLoader(),
            new Class<?>[] {Instrumentation.class},
            (proxy, method, arguments) -> {
              if (method.getName().equals("retransformClasses")) {
                List<String> request = new ArrayList<>();
                for (Class<?> type : (Class<?>[]) arguments[0]) {
                  request.add(type.getName());
                }
                RETRANSFORMED.add(request);
              }
              try {
                return method.invoke(instrumentation, arguments);
              } catch (InvocationTargetException e) {
                throw e.getCause();
              }
            });
  }

  private static String internalName(String name) {
    return name.replace('.', '/');
  }

  private static String sourcePath(String className) {
    String simpleName = className.substring(className.lastIndexOf('.') + 1);
    return ReferenceLines.sourcePath(internalName(className), simpleName + ".java");
  }
}
