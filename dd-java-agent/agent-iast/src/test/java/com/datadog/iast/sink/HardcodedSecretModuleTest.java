package com.datadog.iast.sink;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import com.datadog.iast.IastModuleImplJavaTestBase;
import com.datadog.iast.model.Evidence;
import com.datadog.iast.model.Location;
import com.datadog.iast.model.Vulnerability;
import com.datadog.iast.model.VulnerabilityType;
import datadog.trace.api.iast.InstrumentationBridge;
import datadog.trace.api.iast.sink.HardcodedSecretModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class HardcodedSecretModuleTest extends IastModuleImplJavaTestBase {
  private HardcodedSecretModule module;

  @BeforeEach
  void setup() {
    module = new HardcodedSecretModuleImpl(dependencies);
    InstrumentationBridge.registerIastModule(module);
  }

  @Test
  void checkHardcodedSecretVulnerability() {
    // given
    String value = "value";
    String method = "method";
    String className = "className";
    int line = 1;
    // when
    module.onHardcodedSecret(value, method, className, line);
    // then
    ArgumentCaptor<Vulnerability> captor = ArgumentCaptor.forClass(Vulnerability.class);
    verify(reporter).report(any(), captor.capture());
    assertEvidence(captor.getValue(), value, line, className, method);
  }

  private static void assertVulnerability(Vulnerability vuln, VulnerabilityType expectedVulnType) {
    assertNotNull(vuln);
    assertEquals(expectedVulnType, vuln.getType());
    assertNotNull(vuln.getLocation());
  }

  private static void assertEvidence(
      Vulnerability vuln,
      String expectedEvidence,
      int line,
      String className,
      String methodName
  ) {
    assertVulnerability(vuln, VulnerabilityType.HARDCODED_SECRET);
    Evidence evidence = vuln.getEvidence();
    assertNotNull(evidence);
    assertEquals(expectedEvidence, evidence.getValue());
    Location location = vuln.getLocation();
    assertEquals(className, location.getPath());
    assertEquals(methodName, location.getMethod());
    assertEquals(line, location.getLine());
  }
}
