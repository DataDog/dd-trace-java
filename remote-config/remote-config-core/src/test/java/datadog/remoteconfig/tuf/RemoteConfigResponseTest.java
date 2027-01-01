package datadog.remoteconfig.tuf;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.squareup.moshi.Moshi;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class RemoteConfigResponseTest {

  private static final String KEY_ID =
      "ed7672c9a24abda78872ee32ee71c7cb1d5235e8db4ecbf1ca28b9c50eb75d9e";
  private static final String TARGET_PATH = "datadog/2/ASM_DD/config-id/config";

  private final RemoteConfigResponse.Factory factory =
      new RemoteConfigResponse.Factory(
          new Moshi.Builder().add(Instant.class, new InstantJsonAdapter()).build());

  @TableTest({
    "scenario                 | targets                                                                                                   | cause              ",
    "duplicate top-level key  | \"{'signatures': [], 'signatures': [], 'signed': {'version': 1}}\"                                        | has multiple values",
    "duplicate signed key     | \"{'signatures': [], 'signed': {'version': 1}, 'signed': {'version': 1}}\"                                | has multiple values",
    "duplicate nested key     | \"{'signatures': [], 'signed': {'version': 1, 'version': 1}}\"                                            | has multiple values",
    "duplicate key after null | \"{'signatures': [], 'signed': {'version': null, 'version': 1}}\"                                         | has multiple values",
    "duplicate target path    | \"{'signatures': [], 'signed': {'version': 1, 'targets': {'a/b': {'length': 1}, 'a/b': {'length': 1}}}}\" | has multiple values",
    "fractional long          | \"{'signatures': [], 'signed': {'version': 1.5}}\"                                                        | Expected a long    ",
    "long out of range        | \"{'signatures': [], 'signed': {'version': 9223372036854775808}}\"                                        | Expected a long    ",
    "targets is not object    | '[]'                                                                                                      | not a JSON object  ",
    "trailing data            | \"{'signatures': [], 'signed': {'version': 1}}{'x': 2}\"                                                  | malformed JSON     "
  })
  void malformedTargetsAreRejected(String targets, String cause) {
    RuntimeException exception =
        assertThrows(RuntimeException.class, () -> parse(response(json(targets))));

    assertTrue(exception.getMessage().startsWith("Failed to parse fleet response"));
    assertTrue(hasCauseMessage(exception, cause), () -> "no cause containing: " + cause);
  }

  @Test
  void largeIntegersAreExact() {
    long large = 9007199254740993L; // 2^53 + 1, not representable as a double
    String targets =
        json(
            "{'signatures': [], 'signed': {'version': "
                + large
                + ", 'targets': {'"
                + TARGET_PATH
                + "': {'custom': {'v': "
                + large
                + "}, 'hashes': {}, 'length': "
                + large
                + "}}}}");

    RemoteConfigResponse response = parse(response(targets)).get();

    assertEquals(large, response.getTargetsSigned().version);
    assertEquals(large, response.getUntypedTargetsSigned().get("version"));
    RemoteConfigResponse.Targets.ConfigTarget target = response.getTarget(TARGET_PATH);
    assertEquals(large, target.length);
    assertEquals(large, target.custom.version);
  }

  @Test
  void typedTargetsMatchUntypedSigned() {
    String targets =
        json(
            "{'signatures': [{'keyid': '"
                + KEY_ID
                + "', 'sig': 'the-signature'}],"
                + " 'signed': {'_type': 'targets',"
                + " 'custom': {'opaque_backend_state': 'state'},"
                + " 'expires': '2030-01-02T03:04:05Z',"
                + " 'spec_version': '1.0.0',"
                + " 'targets': {'"
                + TARGET_PATH
                + "': {'custom': {'v': 7}, 'hashes': {'sha256': 'abc123'}, 'length': 42}},"
                + " 'version': 5}}");

    RemoteConfigResponse response = parse(response(targets)).get();

    RemoteConfigResponse.Targets.TargetsSigned typed = response.getTargetsSigned();
    Map<String, Object> untyped = response.getUntypedTargetsSigned();

    assertEquals("targets", typed.type);
    assertEquals(untyped.get("_type"), typed.type);
    assertEquals(5L, typed.version);
    assertEquals(((Number) untyped.get("version")).longValue(), typed.version);
    assertEquals(Instant.parse("2030-01-02T03:04:05Z"), typed.expires);
    assertEquals(Instant.parse((String) untyped.get("expires")), typed.expires);
    assertEquals("state", typed.custom.opaqueBackendState);
    assertEquals(
        ((Map<?, ?>) untyped.get("custom")).get("opaque_backend_state"),
        typed.custom.opaqueBackendState);

    Map<?, ?> untypedTargets = (Map<?, ?>) untyped.get("targets");
    assertEquals(untypedTargets.keySet(), typed.targets.keySet());
    Map<?, ?> untypedTarget = (Map<?, ?>) untypedTargets.get(TARGET_PATH);
    RemoteConfigResponse.Targets.ConfigTarget typedTarget = response.getTarget(TARGET_PATH);
    assertEquals(42L, typedTarget.length);
    assertEquals(((Number) untypedTarget.get("length")).longValue(), typedTarget.length);
    assertEquals("abc123", typedTarget.hashes.get("sha256"));
    assertEquals(untypedTarget.get("hashes"), typedTarget.hashes);
    assertEquals(7L, typedTarget.custom.version);
    assertEquals(
        ((Number) ((Map<?, ?>) untypedTarget.get("custom")).get("v")).longValue(),
        typedTarget.custom.version);

    assertEquals("the-signature", response.getTargetsSignature(KEY_ID));
  }

  @Test
  void absentTargetsYieldsEmpty() {
    assertFalse(parse("{\"client_configs\": []}").isPresent());
  }

  private Optional<RemoteConfigResponse> parse(String body) {
    return factory.fromInputStream(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
  }

  /** Wraps a targets document into a fleet response with its base64-encoded {@code targets}. */
  private static String response(String targets) {
    String encoded = Base64.getEncoder().encodeToString(targets.getBytes(StandardCharsets.UTF_8));
    return "{\"targets\": \"" + encoded + "\", \"target_files\": [], \"client_configs\": []}";
  }

  /** Allows writing JSON with single quotes to keep the inputs readable. */
  private static String json(String singleQuoted) {
    return singleQuoted.replace('\'', '"');
  }

  private static boolean hasCauseMessage(Throwable throwable, String text) {
    for (Throwable t = throwable; t != null; t = t.getCause()) {
      if (t.getMessage() != null && t.getMessage().contains(text)) {
        return true;
      }
    }
    return false;
  }
}
