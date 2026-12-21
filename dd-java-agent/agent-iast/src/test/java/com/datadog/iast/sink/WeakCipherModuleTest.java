package com.datadog.iast.sink;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import com.datadog.iast.Dependencies;
import com.datadog.iast.IastModuleImplJavaTestBase;
import com.datadog.iast.model.Evidence;
import com.datadog.iast.model.Vulnerability;
import com.datadog.iast.model.VulnerabilityType;
import com.datadog.iast.overhead.OverheadController;
import datadog.trace.api.Config;
import datadog.trace.api.iast.sink.WeakCipherModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.tabletest.junit.TableTest;

class WeakCipherModuleTest extends IastModuleImplJavaTestBase {

  private WeakCipherModule module;

  @BeforeEach
  void setup() {
    // Cipher.getInstance behavior before JDK 21, where leading '/' delimiters are skipped
    module = new WeakCipherModuleImpl(dependencies, true);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "DES",
        "DES/CBC/NoPadding",
        "DESede/CBC/NoPadding",
        "DESede",
        "3DES",
        "TripleDES",
        "3des/CBC/NoPadding",
        "tripleDes/CBC/NoPadding",
        " 3DES",
        "TripleDES ",
        "\tTripleDES\t",
        "3des /CBC/NoPadding",
        "tripleDes / CBC / NoPadding",
        "PBEWithMD5AndDES",
        "PBEWithMD5AndTripleDES",
        "PBEWithSHA1AndDESede",
        "PBEWithHmacSHA1AndAES_128",
        "PBEWithHmacSHA224AndAES_128",
        "PBEWithHmacSHA256AndAES_128",
        "PBEWithHmacSHA384AndAES_128",
        "PBEWithHmacSHA512AndAES_128",
        "PBEWithHmacSHA1AndAES_256",
        "PBEWithHmacSHA224AndAES_256",
        "PBEWithHmacSHA256AndAES_256",
        "PBEWithHmacSHA384AndAES_256",
        "PBEWithHmacSHA512AndAES_256",
        "RC2",
        "Blowfish",
        "ARCFOUR",
        "DESedeWrap",
        "PBEWithSHA1AndRC2_128",
        "PBEWithSHA1AndRC4_40",
        "PBEWithSHA1AndRC4_128",
        "PBEWithHmacSHA1AndAES_128",
        "RC4",
        "rc4/ECB/NoPadding",
        "PBE",
        "PBE/CBC/PKCS5Padding",
        "PBE /CBC/PKCS5Padding",
        "1.2.840.113549.3.4",
        "OID.1.2.840.113549.3.4",
        "1.2.840.113549.1.5.3",
        "OID.1.2.840.113549.1.5.3",
        "1.2.840.113549.1.12.1.1",
        "1.2.840.113549.1.12.1.2",
        "1.2.840.113549.1.12.1.3",
        "1.2.840.113549.1.12.1.4",
        "1.2.840.113549.1.12.1.5",
        "1.2.840.113549.1.12.1.6",
        "OID.1.2.840.113549.1.12.1.1",
        "oid.1.2.840.113549.1.12.1.6",
        " DES",
        " DES/CBC/PKCS5Padding",
        " RC4/ECB/NoPadding",
        " PBEWithMD5AndDES",
        "/DES",
        "//DES/CBC/PKCS5Padding",
        "/ DES",
        "//RC4/ECB/NoPadding",
        "/TripleDES",
        "DES/CBC\n/PKCS5Padding",
        "RC4/ECB\r\n/NoPadding"
      })
  void iastModuleVulnerableCipherAlgorithm(String algorithm) {
    // when
    module.onCipherTransformation(algorithm);

    // then
    ArgumentCaptor<Vulnerability> captor = ArgumentCaptor.forClass(Vulnerability.class);
    verify(reporter).report(any(), captor.capture());
    Vulnerability vuln = captor.getValue();
    assertNotNull(vuln);
    assertEquals(VulnerabilityType.WEAK_CIPHER, vuln.getType());
    assertEquals(new Evidence(algorithm), vuln.getEvidence());
    assertNotNull(vuln.getLocation());
    verifyNoMoreInteractions(reporter);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "SecureAlgorithm",
        "3DESOther",
        "TripleDESOther",
        "TripleDES Other",
        "AES",
        "AES/GCM/NoPadding",
        "AES_256/GCM/NoPadding",
        "ChaCha20-Poly1305",
        "RSA/ECB/OAEPWithSHA-256AndMGF1Padding",
        "PBEWithHmacSHA512/256AndAES_256",
        "2.16.840.1.101.3.4.1.41",
        "1.2.840.113549.3.41",
        "1.2.840.113549.1.12.1.7",
        "1.2.840.113549.1.12.1.10",
        "1.2.840.113549.1.5.31",
        "PBEX",
        "/AES/GCM/NoPadding",
        "AES/GCM\n/NoPadding",
        "1.2.840.113549.3.4.1",
        "OID.1.2.840.113549.1.12.1.1.5",
        " /DES"
      })
  void iastModuleNotBlocklistedCipherAlgorithm(String algorithm) {
    // when
    module.onCipherTransformation(algorithm);

    // then
    verifyNoInteractions(reporter);
  }

  @TableTest({
    "scenario             | algorithm               | vulnerable",
    "leading slash        | /DES                    | false     ",
    "leading double slash | //RC4/ECB/NoPadding     | false     ",
    "leading space        | ' DES/CBC/PKCS5Padding' | true      ",
    "plain weak algorithm | DES                     | true      "
  })
  void leadingSlashIsNotStrippedOnJdk21WhereCipherRejectsIt(String algorithm, boolean vulnerable) {
    // setup
    WeakCipherModule jdk21Module = new WeakCipherModuleImpl(dependencies, false);

    // when
    jdk21Module.onCipherTransformation(algorithm);

    // then
    verify(reporter, times(vulnerable ? 1 : 0)).report(any(), any());
    verifyNoMoreInteractions(reporter);
  }

  @ParameterizedTest
  @ValueSource(strings = {"DES", "rc4", "1.2.840.113549.3.4", "PBEWithMD5AndDES"})
  void keyFactoryAlgorithmIsMatchedAsIs(String algorithm) {
    // when
    module.onCipherAlgorithm(algorithm);

    // then
    ArgumentCaptor<Vulnerability> captor = ArgumentCaptor.forClass(Vulnerability.class);
    verify(reporter).report(any(), captor.capture());
    Vulnerability vuln = captor.getValue();
    assertEquals(VulnerabilityType.WEAK_CIPHER, vuln.getType());
    assertEquals(new Evidence(algorithm), vuln.getEvidence());
    verifyNoMoreInteractions(reporter);
  }

  // KeyGenerator and SecretKeyFactory throw for these names, so they must not be reported
  @ParameterizedTest
  @ValueSource(strings = {" DES", "/DES", "\tRC4"})
  void rejectedKeyFactoryNameDoesNotConsumeTheFindingQuota(String algorithm) {
    // setup
    OverheadController quota = mock(OverheadController.class);
    WeakCipherModule keyModule =
        new WeakCipherModuleImpl(
            new Dependencies(Config.get(), reporter, quota, stackWalker, contextProvider), true);

    // when
    keyModule.onCipherAlgorithm(algorithm);

    // then
    verifyNoInteractions(quota, reporter);
  }
}
