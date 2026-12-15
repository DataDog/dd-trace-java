package com.datadog.iast.sink

import datadog.context.ContextKey
import com.datadog.iast.IastModuleImplTestBase
import com.datadog.iast.Reporter
import com.datadog.iast.model.Evidence
import com.datadog.iast.model.Vulnerability
import com.datadog.iast.model.VulnerabilityType
import datadog.trace.api.iast.sink.StacktraceLeakModule
import datadog.trace.bootstrap.instrumentation.api.AgentTracer

class StacktraceLeakModuleTest extends IastModuleImplTestBase {

  void setupSpec() {
    AgentTracer.installLegacyContextManager()
  }
  private StacktraceLeakModule module

  def setup() {
    module = new StacktraceLeakModuleImpl(dependencies)
  }

  @Override
  protected AgentTracer.TracerAPI buildAgentTracer() {
    return Mock(AgentTracer.TracerAPI) {
      span.get(_ as ContextKey) >> span
      currentContext() >> span
      getTraceSegment() >> traceSegment
    }
  }

  @Override
  protected Reporter buildReporter() {
    return Mock(Reporter)
  }

  void 'iast stacktrace leak module'() {
    given:
    def throwable = new Exception('some exception')
    def moduleName = 'moduleName'
    def className = 'className'
    def methodName = 'methodName'

    when:
    module.onStacktraceLeak(throwable, moduleName, className, methodName)

    then:
    span.get(_ as ContextKey) >> span
    1 * tracer.currentContext() >> span
    1 * reporter.report(_, _) >> { args ->
      Vulnerability vuln = args[1] as Vulnerability
      assert vuln != null
      assert vuln.getType() == VulnerabilityType.STACKTRACE_LEAK
      assert vuln.getEvidence() == new Evidence('ExceptionHandler in moduleName \r\nthrown java.lang.Exception')
      assert vuln.getLocation() != null
    }
    0 * _
  }

  void 'iast stacktrace leak no exception'() {
    when:
    module.onStacktraceLeak(null, null, null, null)

    then:
    0 * _
  }
}
