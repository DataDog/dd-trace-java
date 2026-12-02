package completablefuture;

import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.instrumentation.java.completablefuture.CompletableFutureCombinatorInstrumentation;
import datadog.trace.instrumentation.java.concurrent.runnable.RunnableFutureInstrumentation;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.FutureTask;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;
import org.junit.jupiter.api.Test;

/**
 * The CPA wait hooks match exactly the pending-only private wait methods of the running JDK, and
 * nothing on a type that lacks them, so such a JDK keeps no wait hook instead of a wrong one.
 */
class PendingWaitMatcherTest {

  @Test
  void completableFutureWaitHookMatchesWaitingGetAndTimedGet() {
    assertEquals(
        Arrays.asList("timedGet(long)", "waitingGet(boolean)"),
        matching(
            CompletableFuture.class,
            CompletableFutureCombinatorInstrumentation.pendingWaitMethods()));
  }

  @Test
  void futureTaskWaitHookMatchesAwaitDone() {
    assertEquals(
        singletonList("awaitDone(boolean,long)"),
        matching(FutureTask.class, RunnableFutureInstrumentation.pendingWaitMethod()));
  }

  @Test
  void aTypeWithoutThePrivateWaitMethodsMatchesNothing() {
    assertTrue(
        matching(LookAlike.class, CompletableFutureCombinatorInstrumentation.pendingWaitMethods())
            .isEmpty());
    assertTrue(
        matching(LookAlike.class, RunnableFutureInstrumentation.pendingWaitMethod()).isEmpty());
    // the same private method on a FutureTask subclass is not the JDK's awaitDone
    assertTrue(
        matching(TaskLookAlike.class, RunnableFutureInstrumentation.pendingWaitMethod()).isEmpty());
  }

  @Test
  void aWaitMethodReturningAnotherTypeMatchesNothing() {
    assertTrue(
        matching(
                ReturnTypeLookAlike.class,
                CompletableFutureCombinatorInstrumentation.pendingWaitMethods())
            .isEmpty());
    // FutureTask's own awaitDone as a JDK that changed its return type would declare it
    ElementMatcher<? super MethodDescription> awaitDone =
        RunnableFutureInstrumentation.pendingWaitMethod();
    assertTrue(awaitDone.matches(privateFutureTaskMethod(int.class, boolean.class, long.class)));
    assertFalse(awaitDone.matches(privateFutureTaskMethod(long.class, boolean.class, long.class)));
  }

  private static MethodDescription privateFutureTaskMethod(
      Class<?> returnType, Class<?>... parameterTypes) {
    List<TypeDescription.Generic> parameters = new ArrayList<>();
    for (Class<?> parameterType : parameterTypes) {
      parameters.add(TypeDescription.Generic.OfNonGenericType.ForLoadedType.of(parameterType));
    }
    TypeDescription futureTask =
        new TypeDescription.Latent(
            "java.util.concurrent.FutureTask", Modifier.PUBLIC, TypeDescription.Generic.OBJECT);
    return new MethodDescription.Latent(
        futureTask,
        new MethodDescription.Token(
            "awaitDone",
            Modifier.PRIVATE,
            TypeDescription.Generic.OfNonGenericType.ForLoadedType.of(returnType),
            parameters));
  }

  private static List<String> matching(
      Class<?> type, ElementMatcher<? super MethodDescription> matcher) {
    List<String> names = new ArrayList<>();
    for (MethodDescription method :
        TypeDescription.ForLoadedType.of(type).getDeclaredMethods().filter(matcher)) {
      List<String> parameters = new ArrayList<>();
      for (TypeDescription parameter : method.getParameters().asTypeList().asErasures()) {
        parameters.add(parameter.getName());
      }
      names.add(method.getName() + "(" + String.join(",", parameters) + ")");
    }
    names.sort(null);
    return names;
  }

  /** Near misses of each matcher term: visibility, static, parameters and return type. */
  @SuppressWarnings("unused")
  static class LookAlike {
    public Object waitingGet(boolean interruptible) {
      return null;
    }

    private static Object timedGet(long nanos) {
      return null;
    }

    private Object timedGet(int nanos) {
      return null;
    }

    private int waitingGet(long nanos) {
      return 0;
    }

    private long awaitDone(boolean timed, long nanos) {
      return 0;
    }

    private int awaitDone(long nanos) {
      return 0;
    }
  }

  /** The CompletableFuture wait methods with the right parameters but not returning Object. */
  @SuppressWarnings("unused")
  static class ReturnTypeLookAlike {
    private int waitingGet(boolean interruptible) {
      return 0;
    }

    private long timedGet(long nanos) {
      return 0;
    }
  }

  @SuppressWarnings("unused")
  static final class TaskLookAlike extends FutureTask<String> {
    TaskLookAlike() {
      super(() -> "v");
    }

    private int awaitDone(boolean timed, long nanos) {
      return 0;
    }
  }
}
