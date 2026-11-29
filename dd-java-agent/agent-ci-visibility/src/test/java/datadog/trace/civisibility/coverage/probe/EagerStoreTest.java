package datadog.trace.civisibility.coverage.probe;

import static datadog.trace.civisibility.coverage.probe.TestWindow.sharedLines;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.civisibility.coverage.probe.fixtures.EagerStoreWorkload;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.util.BitSet;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Before each run of instructions that can throw, a block stores the probe of the lines it has
 * started, so an exception or a window change during the run finds those lines stored, and the
 * lines after the run are not. Each test runs with the probes of the class file patcher and with
 * those ASM inserts, and checks the lines it expects against the reference too.
 */
@ExtendWith(NoDroppedEntries.class)
class EagerStoreTest {

  private static final String WORKLOAD = EagerStoreWorkload.class.getName();

  private static final String WORKLOAD_FILE =
      ReferenceLines.sourcePath(WORKLOAD.replace('.', '/'), "EagerStoreWorkload.java");

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aThrowingInstructionEndsARunAndTheLinesAfterItAreNotCredited(boolean patcher) {
    int[] lines = methodLines("throwsInRun");
    BitSet expected = lines(lines[0], lines[1]);
    assertEquals(expected, referenceLines("throwsInRun", int[].class, new int[2]));

    FixtureLoader loader = loader(patcher);
    Throwable thrown = call(loader, "throwsInRun", int[].class, new int[2]);

    assertTrue(thrown instanceof ArrayIndexOutOfBoundsException, String.valueOf(thrown));
    assertEquals(expected, sharedLines(loader).get(WORKLOAD_FILE));
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aCallEndsARunSoTheWindowOpenWhenItStartsKeepsTheLinesBeforeIt(boolean patcher) {
    int[] lines = methodLines("callsInRun");
    FixtureLoader loader = loader(patcher);
    TestWindow window = new TestWindow();
    AtomicReference<Map<String, BitSet>> windowLines = new AtomicReference<>();
    Runnable closeWindow = () -> windowLines.set(window.closeAndCollect());

    assertNull(call(loader, "callsInRun", Runnable.class, closeWindow));

    assertEquals(lines(lines[0], lines[1]), windowLines.get().get(WORKLOAD_FILE));
    // a probe holds every line its block started, so the stores after the call repeat the first two
    assertEquals(
        lines(lines[0], lines[1], lines[2], lines[3]), sharedLines(loader).get(WORKLOAD_FILE));
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aBranchInsideARunSplitsIt(boolean patcher) {
    int[] lines = methodLines("branchesInRun");
    BitSet skipped = lines(lines[0], lines[1], lines[3]);
    BitSet taken = lines(lines[0], lines[1], lines[2], lines[3]);
    assertEquals(skipped, referenceLines("branchesInRun", int[].class, new int[2]));
    assertEquals(taken, referenceLines("branchesInRun", int[].class, new int[3]));

    FixtureLoader skipping = loader(patcher);
    call(skipping, "branchesInRun", int[].class, new int[2]);
    FixtureLoader taking = loader(patcher);
    call(taking, "branchesInRun", int[].class, new int[3]);

    assertEquals(skipped, sharedLines(skipping).get(WORKLOAD_FILE));
    assertEquals(taken, sharedLines(taking).get(WORKLOAD_FILE));
  }

  private static FixtureLoader loader(boolean patcher) {
    return new FixtureLoader(null, patcher ? FixtureLoader.PATCHER : FixtureLoader.ASM, WORKLOAD);
  }

  private static BitSet referenceLines(String method, Class<?> parameterType, Object argument) {
    ReferenceLines.drain();
    call(new FixtureLoader(ReferenceLines::instrument, WORKLOAD), method, parameterType, argument);
    return ReferenceLines.drain().get(WORKLOAD_FILE);
  }

  /**
   * Calls a workload method in the classes of a loader.
   *
   * @return what the method threw, or null
   */
  private static Throwable call(
      ClassLoader loader, String method, Class<?> parameterType, Object argument) {
    try {
      Class<?> workload = Class.forName(WORKLOAD, true, loader);
      workload.getMethod(method, parameterType).invoke(null, argument);
      return null;
    } catch (InvocationTargetException e) {
      return e.getCause();
    } catch (ReflectiveOperationException e) {
      throw new AssertionError(e);
    }
  }

  /** The lines of a workload method, in order. */
  private static int[] methodLines(String name) {
    ClassNode workload = new ClassNode();
    String resource = WORKLOAD.replace('.', '/') + ".class";
    try (InputStream in = EagerStoreTest.class.getClassLoader().getResourceAsStream(resource)) {
      new ClassReader(in).accept(workload, 0);
    } catch (IOException e) {
      throw new AssertionError(e);
    }
    TreeSet<Integer> lines = new TreeSet<>();
    for (MethodNode method : workload.methods) {
      if (method.name.equals(name)) {
        for (AbstractInsnNode insn : method.instructions) {
          if (insn instanceof LineNumberNode) {
            lines.add(((LineNumberNode) insn).line);
          }
        }
      }
    }
    return lines.stream().mapToInt(Integer::intValue).toArray();
  }

  private static BitSet lines(int... lines) {
    BitSet set = new BitSet();
    for (int line : lines) {
      set.set(line);
    }
    return set;
  }
}
