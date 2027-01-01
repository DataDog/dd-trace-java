package datadog.remoteconfig.tuf;

import com.squareup.moshi.Json;
import com.squareup.moshi.JsonAdapter;
import com.squareup.moshi.JsonDataException;
import com.squareup.moshi.JsonReader;
import com.squareup.moshi.JsonWriter;
import com.squareup.moshi.Moshi;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.lang.reflect.UndeclaredThrowableException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import okio.Okio;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Handles responses from Remote Configuration */
public class RemoteConfigResponse {
  private static final Logger log = LoggerFactory.getLogger(RemoteConfigResponse.class);

  @Json(name = "client_configs")
  public List<String> clientConfigs;

  @Json(name = "targets")
  private String targetsJson;

  private transient Targets targets;

  @Json(name = "target_files")
  public List<TargetFile> targetFiles;

  public static class Factory {
    private final JsonAdapter<RemoteConfigResponse> adapterRC;
    private final JsonAdapter<Targets> adapterTargets;

    public Factory(Moshi moshi) {
      this.adapterRC = moshi.adapter(RemoteConfigResponse.class);
      this.adapterTargets =
          moshi.newBuilder().add(long.class, STRICT_LONG).build().adapter(Targets.class);
    }

    public Optional<RemoteConfigResponse> fromInputStream(InputStream inputStream) {
      try {
        RemoteConfigResponse response = adapterRC.fromJson(Okio.buffer(Okio.source(inputStream)));
        String targetsJsonBase64 = response.targetsJson;
        if (targetsJsonBase64 == null) {
          return Optional.empty(); // empty response -- no change
        }
        byte[] targetsJsonDecoded =
            Base64.getDecoder().decode(targetsJsonBase64.getBytes(StandardCharsets.ISO_8859_1));
        if (targetsJsonDecoded.length > 0) {
          response.targets = parseTargets(targetsJsonDecoded);
        }
        response.targetsJson = null;
        return Optional.of(response);
      } catch (InterruptedIOException ignored) {
        return Optional.empty();
      } catch (IOException | RuntimeException e) {
        throw new RuntimeException("Failed to parse fleet response: " + e.getMessage(), e);
      }
    }

    /**
     * Parses the targets document once and derives the typed {@link Targets} from that same tree,
     * so the typed targets and the untyped {@code signed} map always hold the same metadata.
     *
     * <p>Malformed documents are rejected: duplicate keys at any depth, trailing data, and a root
     * that is not a JSON object.
     */
    private Targets parseTargets(byte[] targetsJsonDecoded) throws IOException {
      JsonReader reader =
          JsonReader.of(Okio.buffer(Okio.source(new ByteArrayInputStream(targetsJsonDecoded))));
      Object root = readJsonValue(reader);
      if (reader.peek() != JsonReader.Token.END_DOCUMENT) {
        throw new IllegalArgumentException("targets has trailing data after the JSON object");
      }
      if (!(root instanceof Map)) {
        throw new IllegalArgumentException("targets is not a JSON object");
      }
      Map<?, ?> rootMap = (Map<?, ?>) root;
      Targets targets = adapterTargets.fromJsonValue(rootMap);
      @SuppressWarnings("unchecked")
      Map<String, Object> signedUntyped = (Map<String, Object>) rootMap.get("signed");
      targets.targetsSignedUntyped = signedUntyped;
      return targets;
    }

    /**
     * Reads a JSON value into maps, lists, strings, numbers, booleans and nulls.
     *
     * <p>Unlike {@link JsonReader#readJsonValue()}, a duplicate key is rejected even when its first
     * value is null, and integers are kept as exact {@link Long} values instead of doubles.
     */
    private static Object readJsonValue(JsonReader reader) throws IOException {
      switch (reader.peek()) {
        case BEGIN_OBJECT:
          Map<String, Object> map = new LinkedHashMap<>();
          reader.beginObject();
          while (reader.hasNext()) {
            String name = reader.nextName();
            if (map.containsKey(name)) {
              throw new JsonDataException(
                  "Map key '" + name + "' has multiple values at path " + reader.getPath());
            }
            map.put(name, readJsonValue(reader));
          }
          reader.endObject();
          return map;
        case BEGIN_ARRAY:
          List<Object> list = new ArrayList<>();
          reader.beginArray();
          while (reader.hasNext()) {
            list.add(readJsonValue(reader));
          }
          reader.endArray();
          return list;
        case STRING:
          return reader.nextString();
        case NUMBER:
          return readNumber(reader);
        case BOOLEAN:
          return reader.nextBoolean();
        case NULL:
          return reader.nextNull();
        default:
          throw new JsonDataException(
              "Expected a value but was " + reader.peek() + " at path " + reader.getPath());
      }
    }

    private static Number readNumber(JsonReader reader) throws IOException {
      String literal = reader.nextString();
      try {
        return Long.valueOf(literal);
      } catch (NumberFormatException notALong) {
        double value = Double.parseDouble(literal);
        if (Double.isInfinite(value)) {
          throw new JsonDataException(
              "Number " + literal + " is out of range at path " + reader.getPath());
        }
        return value;
      }
    }

    /**
     * Reads {@code long} fields from the exact number literal, rejecting fractions and values out
     * of range instead of truncating them.
     */
    private static final JsonAdapter<Long> STRICT_LONG =
        new JsonAdapter<Long>() {
          @Override
          public Long fromJson(JsonReader reader) throws IOException {
            String literal = reader.nextString();
            try {
              return new BigDecimal(literal).longValueExact();
            } catch (ArithmeticException | NumberFormatException e) {
              throw new JsonDataException(
                  "Expected a long but was " + literal + " at path " + reader.getPath());
            }
          }

          @Override
          public void toJson(JsonWriter writer, Long value) throws IOException {
            writer.value(value);
          }
        };
  }

  public Targets.ConfigTarget getTarget(String configKey) {
    return this.targets.targetsSigned.targets.get(configKey);
  }

  public String getTargetsSignature(String keyId) {
    for (Targets.Signature signature : this.targets.signatures) {
      if (keyId.equals(signature.keyId)) {
        return signature.signature;
      }
    }

    throw new IntegrityCheckException("Missing signature for key " + keyId);
  }

  public Targets.TargetsSigned getTargetsSigned() {
    return this.targets.targetsSigned;
  }

  public Map<String, Object> getUntypedTargetsSigned() {
    return this.targets.targetsSignedUntyped;
  }

  public byte[] getFileContents(String configKey) {

    if (targetFiles == null) {
      throw new MissingContentException("No content for " + configKey);
    }

    try {
      for (TargetFile targetFile : this.targetFiles) {
        if (!configKey.equals(targetFile.path)) {
          continue;
        }

        Targets.ConfigTarget configTarget = getTarget(configKey);
        String hashStr;
        if (configTarget == null
            || configTarget.hashes == null
            || (hashStr = configTarget.hashes.get("sha256")) == null) {
          throw new IntegrityCheckException("No sha256 hash present for " + configKey);
        }
        BigInteger expectedHash = new BigInteger(hashStr, 16);

        String raw = targetFile.raw;
        byte[] decode = Base64.getDecoder().decode(raw);
        BigInteger gottenHash = sha256(decode);
        if (!expectedHash.equals(gottenHash)) {
          throw new IntegrityCheckException(
              "File "
                  + configKey
                  + " does not "
                  + "have the expected sha256 hash: Expected "
                  + expectedHash.toString(16)
                  + ", but got "
                  + gottenHash.toString(16));
        }
        if (decode.length != configTarget.length) {
          throw new IntegrityCheckException(
              "File "
                  + configKey
                  + " does not "
                  + "have the expected length: Expected "
                  + configTarget.length
                  + ", but got "
                  + decode.length);
        }

        return decode;
      }
    } catch (IntegrityCheckException e) {
      throw e;
    } catch (Exception exception) {
      throw new IntegrityCheckException(
          "Could not get file contents from remote config, file " + configKey, exception);
    }

    throw new MissingContentException("No content for " + configKey);
  }

  private static BigInteger sha256(byte[] bytes) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      byte[] hash = digest.digest(bytes);
      return new BigInteger(1, hash);
    } catch (NoSuchAlgorithmException e) {
      throw new UndeclaredThrowableException(e);
    }
  }

  public List<String> getClientConfigs() {
    return this.clientConfigs != null ? this.clientConfigs : Collections.emptyList();
  }

  public static class Targets {
    public List<Signature> signatures;

    @Json(name = "signed")
    public TargetsSigned targetsSigned;

    public transient Map<String, Object> targetsSignedUntyped;

    public static class Signature {
      @Json(name = "keyid")
      public String keyId;

      @Json(name = "sig")
      public String signature;
    }

    public static class TargetsSigned {
      @Json(name = "_type")
      public String type;

      public TargetsCustom custom;
      public Instant expires;

      @Json(name = "spec_version")
      public String specVersion;

      public long version;
      public Map<String, ConfigTarget> targets;

      public static class TargetsCustom {
        @Json(name = "opaque_backend_state")
        public String opaqueBackendState;
      }
    }

    public static class ConfigTarget {
      public ConfigTargetCustom custom;
      public Map<String, String> hashes;
      public long length;

      public static class ConfigTargetCustom {
        @Json(name = "v")
        public long version;
      }
    }
  }

  public static class TargetFile {
    public String path;
    public String raw;
  }
}
