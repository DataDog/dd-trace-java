package com.datadog.debugger.agent;

import static com.datadog.debugger.probe.ProbeDefinitionDeserializer.deserializeLogProbeDefinition;
import static com.datadog.debugger.probe.ProbeDefinitionDeserializer.deserializeMetricProbe;
import static com.datadog.debugger.probe.ProbeDefinitionDeserializer.deserializeSpanDecorationProbe;
import static com.datadog.debugger.probe.ProbeDefinitionDeserializer.deserializeSpanProbe;
import static com.datadog.debugger.probe.ProbeDefinitionDeserializer.deserializeTriggerProbe;
import com.datadog.debugger.probe.LogProbe;
import com.datadog.debugger.probe.ProbeDefinition;
import com.squareup.moshi.JsonAdapter;
import com.squareup.moshi.JsonReader;
import com.squareup.moshi.JsonWriter;
import datadog.trace.bootstrap.debugger.ProbeId;
import datadog.trace.util.SizeCheckedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;
import okio.Okio;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class ConfigurationFileLoader {
  private static final Logger LOGGER = LoggerFactory.getLogger(ConfigurationFileLoader.class);

  /**
   * Loads probe definitions from a file.
   *
   * @param probeErrorHandler receives each probe rejected because its definition is invalid; the
   *     other probes of the file are still loaded
   */
  public static Configuration from(
      Path probeFilePath,
      long maxPayloadSize,
      BiConsumer<ProbeId, Exception> probeErrorHandler
  ) {
    LOGGER.debug("try to load from file...");
    try (InputStream inputStream =
        new SizeCheckedInputStream(new FileInputStream(probeFilePath.toFile()), maxPayloadSize)) {
      byte[] buffer = new byte[4096];
      ByteArrayOutputStream outputStream = new ByteArrayOutputStream(4096);
      int bytesRead;
      do {
        bytesRead = inputStream.read(buffer);
        if (bytesRead > -1) {
          outputStream.write(buffer, 0, bytesRead);
        }
      } while (bytesRead > -1);
      byte[] configContent = outputStream.toByteArray();
      JsonAdapter<List<ProbeDefinition>> adapter = new ProbeFileAdapter(probeErrorHandler);
      List<ProbeDefinition> probeDefinitions = adapter.fromJson(JsonReader.of(Okio.buffer(Okio.source(
          new ByteArrayInputStream(configContent)
      ))));
      return new Configuration(null, probeDefinitions);
    } catch (IOException ex) {
      LOGGER.error("Unable to load config file {}: {}", probeFilePath, ex);
      return null;
    }
  }

  private static class ProbeFileAdapter extends JsonAdapter<List<ProbeDefinition>> {
    private final BiConsumer<ProbeId, Exception> probeErrorHandler;

    ProbeFileAdapter(BiConsumer<ProbeId, Exception> probeErrorHandler) {
      this.probeErrorHandler = probeErrorHandler;
    }

    @Override
    public List<ProbeDefinition> fromJson(JsonReader reader) throws IOException {
      List<ProbeDefinition> probeDefinitions = new ArrayList<>();
      reader.beginArray();
      while (reader.hasNext()) {
        if (reader.peek() == JsonReader.Token.END_ARRAY) {
          reader.endArray();
          break;
        }
        JsonReader jsonPeekReader = reader.peekJson();
        jsonPeekReader.beginObject();
        while (jsonPeekReader.hasNext()) {
          if (jsonPeekReader.selectName(JsonReader.Options.of("type")) == 0) {
            String type = jsonPeekReader.nextString();
            switch (type) {
              case "LOG_PROBE":
                addLogProbe(probeDefinitions, deserializeLogProbeDefinition(reader));
                break;
              case "METRIC_PROBE":
                probeDefinitions.add(deserializeMetricProbe(reader));
                break;
              case "SPAN_PROBE":
                probeDefinitions.add(deserializeSpanProbe(reader));
                break;
              case "SPAN_DECORATION_PROBE":
                probeDefinitions.add(deserializeSpanDecorationProbe(reader));
                break;
              case "TRIGGER_PROBE":
                probeDefinitions.add(deserializeTriggerProbe(reader));
                break;
              default:
                throw new RuntimeException("Unknown type: " + type);
            }
            break;
          } else {
            jsonPeekReader.skipName();
            jsonPeekReader.skipValue();
          }
        }
      }
      return probeDefinitions;
    }

    /**
     * Rejects only this probe when its definition is invalid (e.g. a wrong budget).
     */
    private void addLogProbe(List<ProbeDefinition> probeDefinitions, LogProbe logProbe) {
      try {
        logProbe.initSamplers();
      } catch (IllegalArgumentException ex) {
        LOGGER.warn("Invalid probe definition {}: {}", logProbe.getProbeId(), ex.getMessage());
        probeErrorHandler.accept(logProbe.getProbeId(), ex);
        return;
      }
      probeDefinitions.add(logProbe);
    }

    @Override
    public void toJson(JsonWriter writer, List<ProbeDefinition> value) throws IOException {
      // Implement the logic to write the list of ProbeDefinition to JSON
    }
  }
}
