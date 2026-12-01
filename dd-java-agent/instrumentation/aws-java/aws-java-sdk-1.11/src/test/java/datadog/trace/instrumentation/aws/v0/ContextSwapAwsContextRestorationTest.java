package datadog.trace.instrumentation.aws.v0;

import static datadog.trace.api.config.TraceInstrumentationConfig.LEGACY_CONTEXT_MANAGER_ENABLED;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;

import datadog.context.Context;
import datadog.context.ContextHandle;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.test.junit.utils.config.WithConfig;
import org.tabletest.junit.TableTest;

@WithConfig(key = LEGACY_CONTEXT_MANAGER_ENABLED, value = "false")
class ContextSwapAwsContextRestorationTest extends AwsContextRestorationTest {
  @TableTest({
    "scenario        | requestExecutor",
    "AWSHttpClient   | false          ",
    "RequestExecutor | true           "
  })
  void restorationDoesNotRequireARequest(boolean requestExecutor) {
    Context parent = Context.current();
    Context.setCaptureEnabled(false);
    ContextHandle previous = enter(requestExecutor);
    AgentTracer.blackholeSpan().swap();
    exit(requestExecutor, previous, null, null);
    assertSame(parent, Context.current());
    assertFalse(Context.isCaptureEnabled());
  }
}
