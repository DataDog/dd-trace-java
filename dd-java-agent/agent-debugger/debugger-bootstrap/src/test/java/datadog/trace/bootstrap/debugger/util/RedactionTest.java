package datadog.trace.bootstrap.debugger.util;

import static datadog.trace.api.config.DebuggerConfig.DYNAMIC_INSTRUMENTATION_REDACTED_IDENTIFIERS;
import static datadog.trace.api.config.DebuggerConfig.DYNAMIC_INSTRUMENTATION_REDACTED_TYPES;
import static datadog.trace.api.config.DebuggerConfig.DYNAMIC_INSTRUMENTATION_REDACTION_EXCLUDED_IDENTIFIERS;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.api.Config;
import java.util.Properties;
import org.junit.jupiter.api.Test;

class RedactionTest {

  @Test
  public void basic() {
    assertFalse(Redaction.isRedactedKeyword(null));
    assertFalse(Redaction.isRedactedKeyword(""));
    assertFalse(Redaction.isRedactedKeyword("foobar"));
    assertFalse(Redaction.isRedactedKeyword("@-_$"));
    assertTrue(Redaction.isRedactedKeyword("password"));
    assertTrue(Redaction.isRedactedKeyword("PassWord"));
    assertTrue(Redaction.isRedactedKeyword("pass-word"));
    assertTrue(Redaction.isRedactedKeyword("_Pass-Word_"));
    assertTrue(Redaction.isRedactedKeyword("$pass_worD"));
    assertTrue(Redaction.isRedactedKeyword("@passWord@"));
  }

  @Test
  public void userDefinedKeywords() {
    Config config = config(DYNAMIC_INSTRUMENTATION_REDACTED_IDENTIFIERS, "_MotDePasse,$Passwort");
    try {
      Redaction.addUserDefinedKeywords(config);
      assertTrue(Redaction.isRedactedKeyword("mot-de-passe"));
      assertTrue(Redaction.isRedactedKeyword("Passwort"));
    } finally {
      Redaction.resetUserDefinedKeywords();
    }
  }

  @Test
  public void userDefinedTypes() {
    Config config =
        config(DYNAMIC_INSTRUMENTATION_REDACTED_TYPES, "java.security.Security,javax.security.*");
    try {
      Redaction.addUserDefinedTypes(config);
      assertTrue(Redaction.isRedactedType("java.security.Security"));
      assertTrue(Redaction.isRedactedType("javax.security.SecurityContext"));
    } finally {
      Redaction.clearUserDefinedTypes();
    }
  }

  @Test
  public void exclusions() {
    Redaction.initKeywords(
        config(DYNAMIC_INSTRUMENTATION_REDACTION_EXCLUDED_IDENTIFIERS, "password,_2FA"));
    try {
      assertFalse(Redaction.isRedactedKeyword("password"));
      assertFalse(Redaction.isRedactedKeyword("_2fa"));
    } finally {
      Redaction.initKeywords(Config.get());
    }
  }

  private static Config config(String key, String value) {
    Properties properties = new Properties();
    properties.setProperty(key, value);
    return Config.get(properties);
  }
}
