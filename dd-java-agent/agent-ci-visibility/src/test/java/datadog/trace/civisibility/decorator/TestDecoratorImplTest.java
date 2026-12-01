package datadog.trace.civisibility.decorator;

import static java.util.Arrays.asList;
import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import datadog.trace.api.DDTags;
import datadog.trace.api.sampling.PrioritySampling;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentSpanContext;
import datadog.trace.bootstrap.instrumentation.api.Tags;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.invocation.Invocation;
import org.tabletest.junit.TableTest;

class TestDecoratorImplTest {

  /** Span methods that child implementations are allowed to call in addition to the verified. */
  private static final Set<String> ALLOWED_SPAN_METHODS =
      new HashSet<>(asList("setTag", "setServiceName", "setOperationName"));

  private final AgentSpan span = mock(AgentSpan.class);
  private final AgentSpanContext context = mock(AgentSpanContext.class);

  @ParameterizedTest
  @NullSource
  @ValueSource(strings = {"test-service", "other-service"})
  void testAfterStart(String serviceName) {
    // setup
    Map<String, String> ciTags = new HashMap<>();
    ciTags.put("ci-tag-1", "value");
    ciTags.put("ci-tag-2", "another value");
    TestDecoratorImpl decorator =
        new TestDecoratorImpl("test-component", "session-name", "test-command", ciTags);
    when(span.spanContext()).thenReturn(context);

    // when
    decorator.afterStart(span);

    // then
    verify(span).setTag(Tags.TEST_SESSION_NAME, "session-name");
    verify(span).setTag(Tags.COMPONENT, (CharSequence) "test-component");
    verify(span).spanContext();
    verify(context).setIntegrationName("test-component");
    verify(span).setTag(Tags.TEST_TYPE, decorator.testType());
    verify(span).setSamplingPriority(PrioritySampling.SAMPLER_KEEP);
    verify(span).setTag(DDTags.ORIGIN_KEY, decorator.origin());
    verify(span).setTag(DDTags.HOST_VCPU_COUNT, Runtime.getRuntime().availableProcessors());
    verify(span).setTag("ci-tag-1", "value");
    verify(span).setTag("ci-tag-2", "another value");

    // Want to allow other setTag, setServiceName and setOperationName calls from child
    // implementations.
    assertOnlyAllowedRemainingInteractions(span);
    verifyNoMoreInteractions(context);
  }

  @TableTest({
    "scenario                 | sessionName  | ciJobName   | testCommand  | expectedSessionName     ",
    "explicit session name    | session-name | ci-job-name | test-command | session-name            ",
    "fallback to CI job name  |              | ci-job-name | test-command | ci-job-name-test-command",
    "fallback to test command |              |             | test-command | test-command            "
  })
  void testSessionName(
      String sessionName, String ciJobName, String testCommand, String expectedSessionName) {
    // setup
    TestDecoratorImpl decorator =
        new TestDecoratorImpl(
            "test-component", sessionName, testCommand, singletonMap(Tags.CI_JOB_NAME, ciJobName));
    when(span.spanContext()).thenReturn(context);

    // when
    decorator.afterStart(span);

    // then
    verify(span).spanContext();
    verify(context).setIntegrationName("test-component");
    verify(span).setTag(Tags.TEST_SESSION_NAME, expectedSessionName);
  }

  private static void assertOnlyAllowedRemainingInteractions(Object mock) {
    for (Invocation invocation : mockingDetails(mock).getInvocations()) {
      if (!invocation.isVerified()) {
        assertTrue(
            ALLOWED_SPAN_METHODS.contains(invocation.getMethod().getName()),
            "unexpected interaction: " + invocation);
      }
    }
  }
}
