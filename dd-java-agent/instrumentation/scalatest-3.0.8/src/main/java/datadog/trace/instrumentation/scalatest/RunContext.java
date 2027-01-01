package datadog.trace.instrumentation.scalatest;

import datadog.trace.api.civisibility.CIConstants;
import datadog.trace.api.civisibility.InstrumentationBridge;
import datadog.trace.api.civisibility.NoAutoRetry;
import datadog.trace.api.civisibility.PreventFailureSuppression;
import datadog.trace.api.civisibility.config.TestIdentifier;
import datadog.trace.api.civisibility.config.TestSourceData;
import datadog.trace.api.civisibility.events.TestDescriptor;
import datadog.trace.api.civisibility.events.TestEventsHandler;
import datadog.trace.api.civisibility.events.TestSuiteDescriptor;
import datadog.trace.api.civisibility.execution.TestExecutionPolicy;
import datadog.trace.api.civisibility.execution.TestExecutionTracker;
import datadog.trace.api.civisibility.telemetry.tag.SkipReason;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import javax.annotation.Nullable;
import scala.Option;
import scala.Tuple2;
import scala.collection.Iterator;
import scala.collection.JavaConverters;
import scala.collection.immutable.Map;
import scala.collection.immutable.Set;

public class RunContext {

  private static final ConcurrentMap<Integer, RunContext> CONTEXTS = new ConcurrentHashMap<>();

  public static RunContext getOrCreate(int runStamp) {
    return CONTEXTS.computeIfAbsent(runStamp, RunContext::new);
  }

  public static RunContext get(int runStamp) {
    return CONTEXTS.get(runStamp);
  }

  public static void destroy(int runStamp) {
    RunContext context = CONTEXTS.remove(runStamp);
    if (context != null) {
      context.destroy();
    }
  }

  private final int runStamp;

  private final TestEventsHandler<TestSuiteDescriptor, TestDescriptor> eventHandler =
      InstrumentationBridge.createTestEventsHandler(
          "scalatest", null, null, ScalatestUtils.CAPABILITIES);

  private final java.util.Map<TestIdentifier, SkipReason> skipReasonByTest =
      new ConcurrentHashMap<>();
  private final java.util.Map<TestIdentifier, Collection<String>> tagsByTest =
      new ConcurrentHashMap<>();
  private final ThreadLocal<java.util.Map<TestIdentifier, Deque<TestExecutionPolicy>>>
      executionPolicies = new ThreadLocal<>();
  private final java.util.Map<TestSuiteDescriptor, Integer> activeSuites =
      new ConcurrentHashMap<>();

  public RunContext(int runStamp) {
    this.runStamp = runStamp;
  }

  public int getRunStamp() {
    return runStamp;
  }

  public TestEventsHandler<TestSuiteDescriptor, TestDescriptor> getEventHandler() {
    return eventHandler;
  }

  public SkipReason getSkipReason(TestIdentifier test) {
    return skipReasonByTest.remove(test);
  }

  public boolean itrUnskippable(TestIdentifier test) {
    return tagsByTest
        .getOrDefault(test, Collections.emptyList())
        .contains(CIConstants.Tags.ITR_UNSKIPPABLE_TAG);
  }

  public Collection<String> tags(TestIdentifier test) {
    return tagsByTest.getOrDefault(test, Collections.emptyList());
  }

  /** Exclusions are the only new traits exposed by this integration. */
  public Collection<String> exclusionTags(TestIdentifier test) {
    Collection<String> exclusions = new ArrayList<>();
    for (String tag : tags(test)) {
      if (NoAutoRetry.TAG.equals(tag) || PreventFailureSuppression.TAG.equals(tag)) {
        exclusions.add(tag);
      }
    }
    return exclusions;
  }

  public void populateTags(
      String suiteId,
      Map<String, Set<String>> tags,
      scala.collection.immutable.List<Tuple2<String, Boolean>> namesAndSkipStatuses) {
    Iterator<Tuple2<String, Boolean>> it = namesAndSkipStatuses.iterator();
    while (it.hasNext()) {
      Tuple2<String, Boolean> nameAndSkipStatus = it.next();
      String testName = nameAndSkipStatus._1();
      TestIdentifier test = new TestIdentifier(suiteId, testName, null);
      populateTags(test, tags);
    }
  }

  public scala.collection.immutable.List<Tuple2<String, Boolean>> skip(
      String suiteId,
      scala.collection.immutable.List<Tuple2<String, Boolean>> namesAndSkipStatuses) {
    java.util.List<Tuple2<String, Boolean>> modifiedNamesAndSkipStatuses =
        new ArrayList<>(namesAndSkipStatuses.size());
    Iterator<Tuple2<String, Boolean>> it = namesAndSkipStatuses.iterator();
    while (it.hasNext()) {
      Tuple2<String, Boolean> nameAndSkipStatus = skip(suiteId, it.next());
      modifiedNamesAndSkipStatuses.add(nameAndSkipStatus);
    }
    return JavaConverters.asScalaBuffer(modifiedNamesAndSkipStatuses).toList();
  }

  private Tuple2<String, Boolean> skip(
      String suiteId, Tuple2<String, Boolean> testNameAndSkipStatus) {
    if (testNameAndSkipStatus._2()) {
      return testNameAndSkipStatus; // test already skipped
    }

    String testName = testNameAndSkipStatus._1();
    TestIdentifier test = new TestIdentifier(suiteId, testName, null);

    SkipReason skipReason = eventHandler.skipReason(test, TestSourceData.UNKNOWN, tags(test));
    if (skipReason == null || skipReason == SkipReason.ITR && itrUnskippable(test)) {
      return testNameAndSkipStatus;
    }

    skipReasonByTest.put(test, skipReason);
    return new Tuple2<>(testName, true);
  }

  public void populateTags(TestIdentifier test, Map<String, Set<String>> tags) {
    Option<Set<String>> testTagsOption = tags.get(test.getName());
    if (testTagsOption.isEmpty()) {
      return;
    }

    Set<String> testTags = testTagsOption.get();
    if (testTags != null) {
      tagsByTest.put(test, JavaConverters.asJavaCollection(testTags));
    }
  }

  public boolean skip(TestIdentifier test, Map<String, Set<String>> tags) {
    SkipReason skipReason = eventHandler.skipReason(test, TestSourceData.UNKNOWN, tags(test));
    if (skipReason == null) {
      return false;
    }

    if (skipReason == SkipReason.ITR && itrUnskippable(test)) {
      return false;
    }

    skipReasonByTest.put(test, skipReason);
    return true;
  }

  public void onSuiteStart(TestSuiteDescriptor descriptor, Runnable startAction) {
    activeSuites.compute(
        descriptor,
        (k, count) -> {
          if (count == null) {
            startAction.run();
            return 1;
          }
          return count + 1;
        });
  }

  public void onSuiteFinish(TestSuiteDescriptor descriptor, Runnable finishAction) {
    activeSuites.compute(
        descriptor,
        (k, count) -> {
          if (count == null || count <= 1) {
            finishAction.run();
            return null;
          }
          return count - 1;
        });
  }

  public TestExecutionPolicy createExecutionPolicy(
      TestIdentifier testIdentifier, TestSourceData testSourceData, Collection<String> testTags) {
    TestExecutionPolicy policy =
        eventHandler.executionPolicy(testIdentifier, testSourceData, testTags);
    java.util.Map<TestIdentifier, Deque<TestExecutionPolicy>> threadPolicies =
        executionPolicies.get();
    if (threadPolicies == null) {
      threadPolicies = new HashMap<>();
      executionPolicies.set(threadPolicies);
    }
    threadPolicies.computeIfAbsent(testIdentifier, k -> new ArrayDeque<>()).push(policy);
    return policy;
  }

  @Nullable
  public TestExecutionTracker getExecutionTracker(TestIdentifier testIdentifier) {
    java.util.Map<TestIdentifier, Deque<TestExecutionPolicy>> threadPolicies =
        executionPolicies.get();
    Deque<TestExecutionPolicy> stack =
        threadPolicies != null ? threadPolicies.get(testIdentifier) : null;
    return stack != null ? stack.peek() : null;
  }

  public void removeExecutionPolicy(
      TestIdentifier testIdentifier, TestExecutionPolicy executionPolicy) {
    java.util.Map<TestIdentifier, Deque<TestExecutionPolicy>> threadPolicies =
        executionPolicies.get();
    Deque<TestExecutionPolicy> stack =
        threadPolicies != null ? threadPolicies.get(testIdentifier) : null;
    if (stack != null && stack.removeFirstOccurrence(executionPolicy) && stack.isEmpty()) {
      threadPolicies.remove(testIdentifier);
      if (threadPolicies.isEmpty()) {
        executionPolicies.remove();
      }
    }
  }

  public void destroy() {
    eventHandler.close();
  }
}
