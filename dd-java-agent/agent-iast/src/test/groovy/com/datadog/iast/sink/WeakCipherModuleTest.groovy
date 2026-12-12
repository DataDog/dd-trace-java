package com.datadog.iast.sink

import com.datadog.iast.IastModuleImplTestBase
import com.datadog.iast.Reporter
import com.datadog.iast.model.Evidence
import com.datadog.iast.model.Vulnerability
import com.datadog.iast.model.VulnerabilityType
import datadog.trace.api.iast.sink.WeakCipherModule

class WeakCipherModuleTest extends IastModuleImplTestBase {

  private WeakCipherModule module

  def setup() {
    module = new WeakCipherModuleImpl(dependencies)
  }

  @Override
  protected Reporter buildReporter() {
    return Mock(Reporter)
  }

  void 'iast module vulnerable cipher algorithm'(final String algorithm){
    when:
    module.onCipherAlgorithm(algorithm)

    then:
    1 * reporter.report(_, _) >> { args ->
      Vulnerability vuln = args[1] as Vulnerability
      assert vuln != null
      assert vuln.getType() == VulnerabilityType.WEAK_CIPHER
      assert vuln.getEvidence() == new Evidence(algorithm)
      assert vuln.getLocation() != null
    }
    0 * _

    where:
    algorithm                     | _
    "DES"                         | _
    "DES/CBC/NoPadding"           | _
    "DESede/CBC/NoPadding"        | _
    "DESede"                      | _
    "3DES"                        | _
    "TripleDES"                   | _
    "3des/CBC/NoPadding"          | _
    "tripleDes/CBC/NoPadding"     | _
    " 3DES"                       | _
    "TripleDES "                  | _
    "\tTripleDES\t"               | _
    "3des /CBC/NoPadding"        | _
    "tripleDes / CBC / NoPadding" | _
    "PBEWithMD5AndDES"            | _
    "PBEWithMD5AndTripleDES"      | _
    "PBEWithSHA1AndDESede"        | _
    "PBEWithHmacSHA1AndAES_128"   | _
    "PBEWithHmacSHA224AndAES_128" | _
    "PBEWithHmacSHA256AndAES_128" | _
    "PBEWithHmacSHA384AndAES_128" | _
    "PBEWithHmacSHA512AndAES_128" | _
    "PBEWithHmacSHA1AndAES_256"   | _
    "PBEWithHmacSHA224AndAES_256" | _
    "PBEWithHmacSHA256AndAES_256" | _
    "PBEWithHmacSHA384AndAES_256" | _
    "PBEWithHmacSHA512AndAES_256" | _
    "RC2"                         | _
    "Blowfish"                    | _
    "ARCFOUR"                     | _
    "DESedeWrap"                  | _
    "PBEWithSHA1AndRC2_128"       | _
    "PBEWithSHA1AndRC4_40"        | _
    "PBEWithSHA1AndRC4_128"       | _
    "PBEWithHmacSHA1AndAES_128"   | _
    "RC4"                         | _
    "rc4/ECB/NoPadding"           | _
    "PBE"                         | _
    "PBE/CBC/PKCS5Padding"        | _
    "PBE /CBC/PKCS5Padding"       | _
    "1.2.840.113549.3.4"          | _
    "OID.1.2.840.113549.3.4"      | _
    "1.2.840.113549.1.5.3"        | _
    "OID.1.2.840.113549.1.5.3"    | _
    "1.2.840.113549.1.12.1.1"     | _
    "1.2.840.113549.1.12.1.2"     | _
    "1.2.840.113549.1.12.1.3"     | _
    "1.2.840.113549.1.12.1.4"     | _
    "1.2.840.113549.1.12.1.5"     | _
    "1.2.840.113549.1.12.1.6"     | _
    "OID.1.2.840.113549.1.12.1.1" | _
    "oid.1.2.840.113549.1.12.1.6" | _
    " DES"                        | _
    " DES/CBC/PKCS5Padding"       | _
    " RC4/ECB/NoPadding"          | _
    " PBEWithMD5AndDES"           | _
    "/DES"                        | _
    "//DES/CBC/PKCS5Padding"      | _
    "/ DES"                       | _
    "//RC4/ECB/NoPadding"         | _
    "/TripleDES"                  | _
    "DES/CBC\n/PKCS5Padding"      | _
    "RC4/ECB\r\n/NoPadding"       | _
  }

  void 'iast module not blocklisted cipher algorithm'(final String algorithm){
    when:
    module.onCipherAlgorithm(algorithm)

    then:
    0 * _

    where:
    algorithm << [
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
      "AES/GCM\n/NoPadding"
    ]
  }
}
