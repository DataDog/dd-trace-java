package com.datadog.iast.sink;

import static com.datadog.iast.model.VulnerabilityType.WEAK_CIPHER;
import static com.datadog.iast.overhead.Operations.REPORT_VULNERABILITY;
import static datadog.trace.api.config.IastConfig.IAST_WEAK_CIPHER_ALGORITHMS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.datadog.iast.Dependencies;
import com.datadog.iast.Reporter;
import com.datadog.iast.model.Evidence;
import com.datadog.iast.model.Vulnerability;
import com.datadog.iast.overhead.OverheadController;
import datadog.trace.api.Config;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import datadog.trace.util.stacktrace.StackWalkerFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

@ExtendWith(WithConfigExtension.class)
class WeakCipherWhitespaceTest {

  private final Reporter reporter = mock(Reporter.class);
  private WeakCipherModuleImpl module;

  @BeforeEach
  void setUp() {
    OverheadController overheadController = mock(OverheadController.class);
    when(overheadController.consumeQuota(eq(REPORT_VULNERABILITY), any(), any())).thenReturn(true);

    Dependencies dependencies = mock(Dependencies.class);
    when(dependencies.getConfig()).thenReturn(Config.get());
    when(dependencies.getReporter()).thenReturn(reporter);
    when(dependencies.getOverheadController()).thenReturn(overheadController);
    when(dependencies.getStackWalker()).thenReturn(StackWalkerFactory.INSTANCE);
    module = new WeakCipherModuleImpl(dependencies);
  }

  @ParameterizedTest
  @ValueSource(strings = {" DESede", "\tBlowfish", " \tRC2 / CBC / PKCS5Padding "})
  void reportsPaddedWeakCiphers(String transformation) {
    module.onCipherAlgorithm(transformation);

    assertReported(transformation);
  }

  @ParameterizedTest
  @ValueSource(strings = {" AES/CBC/PKCS5Padding", "\tTripleDESOther"})
  void ignoresPaddedNamesOutsideTheDefaultPattern(String transformation) {
    module.onCipherAlgorithm(transformation);

    verifyNoInteractions(reporter);
  }

  @Test
  @WithConfig(key = IAST_WEAK_CIPHER_ALGORITHMS, value = "^\\tRC2 $")
  void customPatternMatchesUppercaseInputWithOriginalWhitespace() {
    String transformation = "\trc2 ";
    module.onCipherAlgorithm(transformation);
    module.onCipherAlgorithm(" RC2 ");
    module.onCipherAlgorithm("RC2");
    module.onCipherAlgorithm(" DESede");

    assertReported(transformation);
  }

  private void assertReported(String transformation) {
    ArgumentCaptor<Vulnerability> captor = ArgumentCaptor.forClass(Vulnerability.class);
    verify(reporter).report(any(), captor.capture());
    Vulnerability vulnerability = captor.getValue();
    assertEquals(WEAK_CIPHER, vulnerability.getType());
    assertEquals(new Evidence(transformation), vulnerability.getEvidence());
  }
}
