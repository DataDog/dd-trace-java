package datadog.trace.instrumentation.junit5.execution;

import static java.util.Collections.singletonList;

import datadog.trace.agent.tooling.muzzle.Reference;
import datadog.trace.agent.tooling.muzzle.ReferenceProvider;
import datadog.trace.instrumentation.junit5.JUnitPlatformUtils;
import datadog.trace.util.MethodHandles;
import java.lang.invoke.MethodHandle;
import java.util.Arrays;
import java.util.Collection;
import javax.annotation.Nullable;
import net.bytebuddy.pool.TypePool;
import org.junit.platform.commons.util.ClassLoaderUtils;
import org.junit.platform.engine.EngineExecutionListener;
import org.junit.platform.engine.TestDescriptor;
import org.junit.platform.engine.support.hierarchical.EngineExecutionContext;
import org.junit.platform.engine.support.hierarchical.HierarchicalTestExecutorService;
import org.junit.platform.engine.support.hierarchical.ThrowableCollector;

public class TestTaskHandle {

  private static final MethodHandles METHOD_HANDLES =
      new MethodHandles(ClassLoaderUtils.getDefaultClassLoader());

  private static final String TEST_TASK_CLASS =
      "org.junit.platform.engine.support.hierarchical.NodeTestTask";
  private static final String TEST_TASK_CONTEXT_CLASS =
      "org.junit.platform.engine.support.hierarchical.NodeTestTaskContext";
  private static final String EXECUTOR_SERVICE_FIELD = "executorService";

  private static final MethodHandle TEST_DESCRIPTOR_GETTER =
      METHOD_HANDLES.privateFieldGetter(TEST_TASK_CLASS, "testDescriptor");

  private static final MethodHandle PARENT_CONTEXT_GETTER =
      METHOD_HANDLES.privateFieldGetter(TEST_TASK_CLASS, "parentContext");
  private static final MethodHandle PARENT_CONTEXT_SETTER =
      METHOD_HANDLES.privateFieldSetter(TEST_TASK_CLASS, "parentContext");

  /** NodeTestTask's {@code (NodeTestTaskContext, TestDescriptor)} constructor (1.3.1+) */
  private static final Class<?> TEST_TASK_CONTEXT_CLASS_REF =
      JUnitPlatformUtils.loadClass(TEST_TASK_CONTEXT_CLASS);

  private static final MethodHandle TEST_TASK_CONSTRUCTOR =
      TEST_TASK_CONTEXT_CLASS_REF != null
          ? METHOD_HANDLES.constructor(
              TEST_TASK_CLASS, TEST_TASK_CONTEXT_CLASS_REF, TestDescriptor.class)
          : null;

  /** NodeTestTask's four-argument constructor before NodeTestTaskContext was introduced (1.3.0). */
  private static final MethodHandle LEGACY_TEST_TASK_CONSTRUCTOR =
      TEST_TASK_CONTEXT_CLASS_REF == null
          ? METHOD_HANDLES.constructor(
              TEST_TASK_CLASS,
              TestDescriptor.class,
              EngineExecutionListener.class,
              HierarchicalTestExecutorService.class,
              ThrowableCollector.Factory.class)
          : null;

  private static final MethodHandle EXECUTOR_SERVICE_GETTER =
      TEST_TASK_CONTEXT_CLASS_REF == null
          ? METHOD_HANDLES.privateFieldGetter(TEST_TASK_CLASS, EXECUTOR_SERVICE_FIELD)
          : null;

  private static final MethodHandle THROWABLE_COLLECTOR_FACTORY_GETTER =
      METHOD_HANDLES.privateFieldGetter(TEST_TASK_CLASS, "throwableCollectorFactory");
  private static final MethodHandle TASK_CONTEXT_THROWABLE_COLLECTOR_FACTORY_GETTER =
      METHOD_HANDLES.privateFieldGetter(TEST_TASK_CONTEXT_CLASS, "throwableCollectorFactory");

  private static final MethodHandle EXECUTION_LISTENER_GETTER =
      METHOD_HANDLES.privateFieldGetter(TEST_TASK_CLASS, "listener");
  private static final MethodHandle TASK_CONTEXT_GETTER =
      METHOD_HANDLES.privateFieldGetter(TEST_TASK_CLASS, "taskContext");
  private static final MethodHandle TASK_CONTEXT_EXECUTION_LISTENER_GETTER =
      METHOD_HANDLES.privateFieldGetter(TEST_TASK_CONTEXT_CLASS, "listener");

  public static final class MuzzleHelper implements ReferenceProvider {
    @Override
    public Iterable<Reference> buildReferences(TypePool typePool) {
      if (typePool.describe(TEST_TASK_CONTEXT_CLASS).isResolved()) {
        // junit-platform-engine 1.3.1+
        return Arrays.asList(
            new Reference.Builder(TEST_TASK_CLASS)
                .withField(
                    new String[0],
                    0,
                    "taskContext",
                    'L' + TEST_TASK_CONTEXT_CLASS.replace('.', '/') + ';')
                .build(),
            new Reference.Builder(TEST_TASK_CONTEXT_CLASS)
                .withField(
                    new String[0],
                    0,
                    "listener",
                    "Lorg/junit/platform/engine/EngineExecutionListener;")
                .build());
      } else {
        // junit-platform-engine 1.3.0
        return singletonList(
            new Reference.Builder(TEST_TASK_CLASS)
                .withField(
                    new String[0],
                    0,
                    "listener",
                    "Lorg/junit/platform/engine/EngineExecutionListener;")
                .withField(
                    new String[0],
                    0,
                    EXECUTOR_SERVICE_FIELD,
                    "Lorg/junit/platform/engine/support/hierarchical/HierarchicalTestExecutorService;")
                .build());
      }
    }

    public static Collection<? extends Reference> compileReferences() {
      return singletonList(
          new Reference.Builder(TEST_TASK_CLASS)
              .withField(
                  new String[0], 0, "testDescriptor", "Lorg/junit/platform/engine/TestDescriptor;")
              .withField(
                  new String[0],
                  0,
                  "parentContext",
                  "Lorg/junit/platform/engine/support/hierarchical/EngineExecutionContext;")
              .withField(
                  new String[0],
                  0,
                  "throwableCollector",
                  "Lorg/junit/platform/engine/support/hierarchical/ThrowableCollector;")
              .build());
    }
  }

  private final HierarchicalTestExecutorService.TestTask testTask;

  @Nullable
  private final Object /* org.junit.platform.engine.support.hierarchical.NodeTestTaskContext */
      testTaskContext;

  public TestTaskHandle(HierarchicalTestExecutorService.TestTask testTask) {
    this(testTask, METHOD_HANDLES.invoke(TASK_CONTEXT_GETTER, testTask));
  }

  TestTaskHandle(
      HierarchicalTestExecutorService.TestTask testTask, @Nullable Object testTaskContext) {
    this.testTask = testTask;
    this.testTaskContext = testTaskContext;
  }

  public TestDescriptor getTestDescriptor() {
    return METHOD_HANDLES.invoke(TEST_DESCRIPTOR_GETTER, testTask);
  }

  public EngineExecutionContext getParentContext() {
    return METHOD_HANDLES.invoke(PARENT_CONTEXT_GETTER, testTask);
  }

  /**
   * Returns whether a fresh retry {@code NodeTestTask} can be constructed without mutating final
   * fields.
   */
  public boolean canCreateRetryTask() {
    if (PARENT_CONTEXT_SETTER == null) {
      return false;
    }
    if (testTaskContext != null) {
      return TEST_TASK_CONSTRUCTOR != null;
    }
    return LEGACY_TEST_TASK_CONSTRUCTOR != null
        && EXECUTOR_SERVICE_GETTER != null
        && getListener() != null
        && METHOD_HANDLES.invoke(EXECUTOR_SERVICE_GETTER, testTask) != null
        && getThrowableCollectorFactory() != null;
  }

  /**
   * Creates a fresh task for the retry descriptor using the original task's execution
   * infrastructure, or returns {@code null} if the task cannot be constructed.
   */
  @Nullable
  public HierarchicalTestExecutorService.TestTask createRetryTask(
      TestDescriptor descriptor, EngineExecutionContext parentContext) {
    if (PARENT_CONTEXT_SETTER == null) {
      return null;
    }
    HierarchicalTestExecutorService.TestTask retryTask;
    if (testTaskContext != null) {
      if (TEST_TASK_CONSTRUCTOR == null) {
        return null;
      }
      retryTask = METHOD_HANDLES.invoke(TEST_TASK_CONSTRUCTOR, testTaskContext, descriptor);
    } else {
      if (LEGACY_TEST_TASK_CONSTRUCTOR == null || EXECUTOR_SERVICE_GETTER == null) {
        return null;
      }
      Object listener = getListener();
      Object executorService = METHOD_HANDLES.invoke(EXECUTOR_SERVICE_GETTER, testTask);
      Object throwableCollectorFactory = getThrowableCollectorFactory();
      if (listener == null || executorService == null || throwableCollectorFactory == null) {
        return null;
      }
      retryTask =
          METHOD_HANDLES.invoke(
              LEGACY_TEST_TASK_CONSTRUCTOR,
              descriptor,
              listener,
              executorService,
              throwableCollectorFactory);
    }
    if (retryTask == null) {
      return null;
    }
    METHOD_HANDLES.invoke(PARENT_CONTEXT_SETTER, retryTask, parentContext);
    return retryTask;
  }

  public EngineExecutionListener getListener() {
    return testTaskContext != null
        ? METHOD_HANDLES.invoke(TASK_CONTEXT_EXECUTION_LISTENER_GETTER, testTaskContext)
        : METHOD_HANDLES.invoke(EXECUTION_LISTENER_GETTER, testTask);
  }

  public ThrowableCollector.Factory getThrowableCollectorFactory() {
    return testTaskContext != null
        ? METHOD_HANDLES.invoke(TASK_CONTEXT_THROWABLE_COLLECTOR_FACTORY_GETTER, testTaskContext)
        : METHOD_HANDLES.invoke(THROWABLE_COLLECTOR_FACTORY_GETTER, testTask);
  }

  public void execute() {
    testTask.execute();
  }
}
