package com.datadog.iast.sink

import com.datadog.iast.IastModuleImplTestBase
import com.datadog.iast.Reporter
import com.datadog.iast.model.Evidence
import com.datadog.iast.model.Vulnerability
import com.datadog.iast.model.VulnerabilityType
import com.datadog.iast.overhead.Operations
import datadog.trace.api.iast.sink.WeakRandomnessModule

import java.security.SecureRandom
import java.util.concurrent.ThreadLocalRandom

class WeakRandomnessModuleTest extends IastModuleImplTestBase {

  private static class CustomSecureRandom extends Random {}

  private static class MixedCaseSeCuReRng extends Random {}

  private WeakRandomnessModule module

  def setup() {
    module = new WeakRandomnessModuleImpl(dependencies)
  }

  @Override
  protected Reporter buildReporter() {
    return Mock(Reporter)
  }

  void 'test weak randomness detection'() {
    when:
    module.onWeakRandom(evidence)

    then: 'report is called with current active span'
    if (secure) {
      0 * _
    } else {
      tracer.activeSpan() >> span
      1 * reporter.report(span, _) >> { args ->
        Vulnerability vuln = args[1] as Vulnerability
        assert vuln != null
        assert vuln.getType() == VulnerabilityType.WEAK_RANDOMNESS
        assert vuln.getEvidence() == new Evidence(evidence.name)
        assert vuln.getLocation() != null
      }
    }

    when: 'called repeatedly to exercise cached ClassValue lookup'
    module.onWeakRandom(evidence)

    then: 'report is called with a new span if no active span'
    if (secure) {
      0 * _
    } else {
      tracer.activeSpan() >> null
      1 * reporter.report(null, _) >> { args ->
        Vulnerability vuln = args[1] as Vulnerability
        assert vuln != null
        assert vuln.getType() == VulnerabilityType.WEAK_RANDOMNESS
        assert vuln.getEvidence() == new Evidence(evidence.name)
        assert vuln.getLocation() != null
      }
    }

    where:
    evidence           | secure
    Random             | false
    ThreadLocalRandom  | false
    SecureRandom       | true
    CustomSecureRandom | true
    MixedCaseSeCuReRng | true
  }

  void 'test nothing is reported if no quota available'() {
    when:
    module.onWeakRandom(evidence)
    module.onWeakRandom(evidence)

    then:
    overheadController.consumeQuota(Operations.REPORT_VULNERABILITY, span, VulnerabilityType.WEAK_RANDOMNESS) >> false
    0 * _

    where:
    evidence << [Random, ThreadLocalRandom]
  }
}
