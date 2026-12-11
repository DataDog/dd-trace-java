package datadog.footprint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import java.lang.ref.WeakReference;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

public class FootprintTest {
  @Test
  void catalogueProjectsTheJointSwitchesOntoPackagedIntegrationIds() {
    var joint = FootprintCatalogue.mapping(WorkloadProfile.SPRING_MESSAGING);
    assertEquals(
        Map.of(
            "spring-web", List.of("spring-web"),
            "servlet", List.of("servlet", "servlet-service", "servlet-filter"),
            "jdbc", List.of("jdbc", "jdbc-datasource"),
            "java-concurrent", List.of("java_concurrent"),
            "kafka", List.of("kafka"),
            "aws-sqs", List.of("sqs", "aws-sdk"),
            "aws-s3", List.of("s3")),
        joint);
  }

  @Test
  void catalogueRejectsThePriorJointProfile(@TempDir Path directory) throws Exception {
    Path agent = Files.createFile(directory.resolve("agent.jar"));
    Path output = directory.resolve("instrumentation-catalogue.json");
    Footprint.write(
        directory.resolve("catalogue.json"),
        Map.of("profileId", "spring-messaging", "schemaVersion", 3, "models", List.of(Map.of())));

    assertThrows(
        IllegalArgumentException.class,
        () -> FootprintCatalogue.assemble(agent, output, directory));
    assertFalse(Files.exists(output));
  }

  @Test
  void jointCatalogueFitsIndependentAxesAndOneSharedBase(@TempDir Path directory) throws Exception {
    var config = new Footprint.Config();
    config.profile = WorkloadProfile.SPRING_MESSAGING.id;
    config.concurrentRequests = List.of(4, 8, 16);
    var profile = config.workload();
    Footprint.write(directory.resolve("run.json"), Map.of("runVersion", 2, "config", config));
    for (int selection : config.selections) {
      for (int repetition = 0; repetition < config.repetitions; repetition++) {
        var snapshots = new ArrayList<Map<String, Object>>();
        long fixed = selection < 0 ? 0 : 1000 + 100 * Integer.bitCount(selection);
        if (selection == profile.fullSelection()) fixed += repetition == 2 ? 80 : 60;
        long requestUnit = selection < 0 ? 0 : 9 + ((selection & 1) != 0 ? 4 : 0);
        long messageUnit = selection < 0 ? 0 : 3 + ((selection & 4) != 0 ? 7 : 0);
        var idle = new Footprint.Counts(0, 0);
        for (String phase : List.of("startup", "idle", "buffered", "active", "drained")) {
          for (var counts :
              phase.equals("active") || phase.equals("drained")
                  ? config.activeCounts()
                  : List.of(idle)) {
            long bytes =
                phase.equals("active")
                    ? fixed + counts.requests() * requestUnit + counts.messages() * messageUnit
                    : fixed;
            snapshots.add(
                Map.of(
                    "phase",
                    phase,
                    "concurrentRequests",
                    counts.requests(),
                    "concurrentMessages",
                    counts.messages(),
                    "heapUsedBytes",
                    bytes + 4000,
                    "heapGraph",
                    Map.of("bytes", bytes, "unreadableFields", Map.of()),
                    "applicationSamples",
                    Map.of(),
                    "metaspace",
                    Map.of("usedBytes", fixed, "committedBytes", fixed)));
          }
        }
        Footprint.write(
            directory.resolve("selection-" + selection + "-run-" + repetition + ".json"),
            Map.of("selection", selection, "repetition", repetition, "snapshots", snapshots));
      }
    }
    Footprint.compile(directory);
    var catalogue =
        Footprint.JSON.fromJson(
            Files.readString(directory.resolve("catalogue.json")), JsonObject.class);
    assertEquals(3, catalogue.get("schemaVersion").getAsInt());
    assertEquals("validated", catalogue.get("status").getAsString());
    for (var entry : catalogue.getAsJsonArray("models")) {
      var model = entry.getAsJsonObject();
      if (!model.get("phase").getAsString().equals("active")
          || !model.get("metric").getAsString().equals("heapGraphBytes")) continue;
      List<FootprintModel.Term> terms = new ArrayList<>();
      for (var item : model.getAsJsonArray("terms"))
        terms.add(Footprint.JSON.fromJson(item, FootprintModel.Term.class));
      assertEquals(
          1,
          terms.stream()
              .filter(term -> term.basis().equals("fixed") && term.requires().isEmpty())
              .count());
      assertEquals(2, model.get("fitRepetitions").getAsInt());
      assertEquals(
          1000 + profile.features.size() * 100 + 60 + 4 * 13 + 16 * 10,
          FootprintModel.predict(
              profile,
              terms,
              profile.fullSelection(),
              Map.of("liveRequests", 4d, "liveMessages", 16d)));
      assertEquals(
          1000 + profile.features.size() * 100 + 60 + 16 * 13 + 4 * 10,
          FootprintModel.predict(
              profile,
              terms,
              profile.fullSelection(),
              Map.of("liveRequests", 16d, "liveMessages", 4d)));
      assertTrue(
          model.getAsJsonArray("validation").asList().stream()
              .map(item -> item.getAsJsonObject())
              .anyMatch(item ->
                  item.get("selection").getAsInt() == 69
                      && item.get("concurrentRequests").getAsInt() == 4
                      && item.get("concurrentMessages").getAsInt() == 16
                      && item.has("activeTraffic")));
      return;
    }
    throw new AssertionError("Missing active heap model");
  }

  @Test
  void countsSharedObjectsOnceAndHandlesCycles() {
    byte[] shared = new byte[128];
    var left = new ArrayList<Object>();
    var right = new ArrayList<Object>();
    left.add(left);
    left.add(shared);
    right.add(shared);
    var roots = List.of(new HeapGraph.Root("left", left), new HeapGraph.Root("right", right));
    var result = HeapGraph.measure(roots);
    assertEquals(1L, result.classCounts().get("[B"));
    assertTrue(result.components().get("shared") >= 128);
    assertEquals(
        result.bytes(), result.components().values().stream().mapToLong(Long::longValue).sum());
    var repeated = new ArrayList<>(roots);
    repeated.addAll(roots);
    assertEquals(result.bytes(), HeapGraph.measure(repeated).bytes());
  }

  @Test
  void identityAccountingPreservesEqualDistinctObjects() {
    var first = new ArrayList<>(List.of("same"));
    var second = new ArrayList<>(List.of("same"));
    assertEquals(first, second);
    var result =
        HeapGraph.measure(List.of(new HeapGraph.Root("test", new Object[] {first, second})));
    assertEquals(2L, result.classCounts().get(ArrayList.class.getName()));
  }

  @Test
  void metadataRootsOnlyAddPreviouslyUnseenIdentities() {
    byte[] shared = new byte[128];
    byte[] metadata = new byte[192];
    var originals = List.of(new HeapGraph.Root("tracing", shared));
    var extended = new ArrayList<>(originals);
    extended.add(new HeapGraph.Root("agent-metadata", shared));
    extended.add(new HeapGraph.Root("agent-metadata", metadata));
    var measured = HeapGraph.measure(extended);
    assertEquals(
        measured.bytes() - HeapGraph.measure(originals).bytes(),
        measured.additionalAgentMetadataBytes());
    assertEquals(
        measured.additionalAgentMetadataBytes(), measured.components().get("agent-metadata"));
    assertEquals(2L, measured.classCounts().get("[B"));
  }

  @Test
  void weakReferentsAndThreadGraphsAreBoundaries() {
    Object referent = new byte[1024];
    var result =
        HeapGraph.measure(
            List.of(
                new HeapGraph.Root("test", new WeakReference<>(referent)),
                new HeapGraph.Root("test", Thread.currentThread())));
    assertFalse(result.classCounts().containsKey("[B"));
    assertTrue(result.boundaries().containsKey("java.lang.ref.Reference.referent"));
    assertTrue(result.boundaries().containsKey(Thread.currentThread().getClass().getName()));
  }

  @Test
  void jointCostsAreAdditiveWithSignedInteractionTerms() {
    // Two independently measured features share 40 bytes.
    var measurements = new TreeMap<Integer, Double>();
    for (int selection = 0; selection < 8; selection++) {
      double value = 100;
      if ((selection & 1) != 0) {
        value += 20;
      }
      if ((selection & 2) != 0) {
        value += 60;
      }
      if ((selection & 4) != 0) {
        value += 80;
      }
      if ((selection & 6) == 6) {
        value -= 40;
      }
      measurements.put(selection, value);
    }
    var terms = FootprintModel.fit(WorkloadProfile.SERVLET_JDBC, measurements, "fixed");
    assertEquals(220, FootprintModel.predict(WorkloadProfile.SERVLET_JDBC, terms, 7, Map.of()));
    assertTrue(terms.stream().anyMatch(term -> term.bytes() == -40));
    measurements.put(7, 999999.0);
    assertEquals(terms, FootprintModel.fit(WorkloadProfile.SERVLET_JDBC, measurements, "fixed"));
  }

  @Test
  void liveCountsScaleAndHigherOrderInteractionsFailValidation() {
    var terms =
        List.of(
            new FootprintModel.Term(List.of(), "fixed", 100),
            new FootprintModel.Term(List.of("servlet"), "liveRequests", 24));
    assertEquals(
        196,
        FootprintModel.predict(
            WorkloadProfile.SERVLET_JDBC, terms, 2, Map.of("liveRequests", 4.0)));
    assertEquals(
        100,
        FootprintModel.predict(
            WorkloadProfile.SERVLET_JDBC, terms, 0, Map.of("liveRequests", 4.0)));
    assertFalse(FootprintModel.validate(400, 196).withinTarget());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            FootprintModel.predict(
                WorkloadProfile.SERVLET_JDBC, terms, 2, Map.of("liveRequests", -1.0)));
  }

  @Test
  void rangesAndZeroMeasurementsStayFinite() {
    assertEquals(
        new FootprintModel.Range(1, 2.5, 4), FootprintModel.range(List.of(4.0, 1.0, 2.0, 3.0)));
    assertTrue(FootprintModel.validate(0, 0).withinTarget());
    assertFalse(FootprintModel.validate(0, 1).withinTarget());
    assertThrows(IllegalArgumentException.class, () -> FootprintModel.range(List.of(Double.NaN)));
    assertThrows(
        IllegalArgumentException.class,
        () -> FootprintModel.fit(WorkloadProfile.SERVLET_JDBC, Map.of(), "fixed"));
  }

  @Test
  void jsonRoundTripPreservesNegativeAdjustmentsAndActivation() {
    var original = new FootprintModel.Term(List.of("servlet", "jdbc"), "fixed", -40);
    var restored =
        Footprint.JSON.fromJson(Footprint.JSON.toJson(original), FootprintModel.Term.class);
    assertEquals(original, restored);
    assertEquals(
        -40, FootprintModel.predict(WorkloadProfile.SERVLET_JDBC, List.of(restored), 6, Map.of()));
    assertEquals(
        0, FootprintModel.predict(WorkloadProfile.SERVLET_JDBC, List.of(restored), 2, Map.of()));
  }

  @Test
  void capturesAreExplicitlyConfiguredAndInvalidCountsAreRejected() {
    var properties = Footprint.properties(WorkloadProfile.SERVLET_JDBC, 7, 8126);
    assertEquals("false", properties.get("dd.integrations.enabled"));
    assertEquals("false", properties.get("dd.remote_configuration.enabled"));
    assertEquals("false", properties.get("dd.instrumentation.telemetry.enabled"));
    assertEquals("false", properties.get("dd.feature.flags.enabled"));
    assertEquals(
        "false", properties.get("dd.dynamic.instrumentation.source.file.tracking.enabled"));
    assertEquals("0", properties.get("dd.trace.flush.interval"));
    assertEquals("true", properties.get("dd.iast.enabled"));
    assertEquals("true", properties.get("dd.trace.servlet.enabled"));
    assertEquals("true", properties.get("dd.trace.jdbc.enabled"));
    assertEquals(
        "false",
        Footprint.properties(WorkloadProfile.SERVLET_JDBC, 0, 8126).get("dd.trace.jdbc.enabled"));
    assertThrows(IllegalArgumentException.class, () -> new Footprint.Config().validate());
  }

  @Test
  void effectiveConfigurationRejectsMissingOrUnexpectedlyEnabledProducts() {
    JsonObject effective = new JsonObject();
    effective.addProperty("InstrumenterConfig.isTraceEnabled", true);
    effective.addProperty("InstrumenterConfig.getIastActivation", "FULLY_ENABLED");
    effective.addProperty("InstrumenterConfig.getAppSecActivation", "FULLY_DISABLED");
    effective.addProperty("Config.getTraceFlushIntervalSeconds", 0.0);
    for (String getter :
        List.of("isFeatureFlaggingEnabled", "isTelemetryEnabled", "isProfilingEnabled")) {
      effective.addProperty("InstrumenterConfig." + getter, false);
    }
    for (String getter :
        List.of(
            "isRemoteConfigEnabled",
            "isJmxFetchEnabled",
            "isDynamicInstrumentationEnabled",
            "isDebuggerSourceFileTrackingEnabled",
            "isDataStreamsEnabled",
            "isCiVisibilityEnabled",
            "isLlmObsEnabled")) {
      effective.addProperty("Config." + getter, false);
    }
    Footprint.verifyEffectiveConfig(effective, WorkloadProfile.SERVLET_JDBC, 7);
    assertThrows(
        IllegalStateException.class,
        () -> Footprint.verifyEffectiveConfig(effective, WorkloadProfile.SERVLET_JDBC, 0));
    effective.addProperty("Config.isRemoteConfigEnabled", true);
    assertThrows(
        IllegalStateException.class,
        () -> Footprint.verifyEffectiveConfig(effective, WorkloadProfile.SERVLET_JDBC, 7));
    assertThrows(
        IllegalStateException.class,
        () -> Footprint.verifyEffectiveConfig(new JsonObject(), WorkloadProfile.SERVLET_JDBC, 7));
  }

  @Test
  void parsesTheRunningJdksMetaspaceWithoutDoubleCountingClassSpace() throws Exception {
    String raw =
        Footprint.command(
            List.of(
                Path.of(System.getProperty("java.home"), "bin", "jcmd").toString(),
                Long.toString(ProcessHandle.current().pid()),
                "VM.metaspace",
                "scale=1"));
    var parsed = Footprint.parseMetaspace(raw);
    assertTrue(parsed.get("usedBytes").getAsLong() > 0);
    assertTrue(parsed.get("committedBytes").getAsLong() >= parsed.get("usedBytes").getAsLong());
    assertNotNull(parsed.get("method"));
    assertThrows(IllegalArgumentException.class, () -> Footprint.parseMetaspace("unexpected"));
  }

  @Test
  void catalogueValidatesHeldOutDataAndPreservesAccounting(@TempDir Path directory)
      throws Exception {
    var config = new Footprint.Config();
    config.concurrentRequests = List.of(1, 4, 8);
    config.calibrationRequests = List.of(1, 4);
    Footprint.write(directory.resolve("run.json"), Map.of("runVersion", 2, "config", config));
    for (int selection = -1; selection <= 7; selection++) {
      for (int repetition = 0; repetition < 3; repetition++) {
        List<Map<String, Object>> snapshots = new ArrayList<>();
        for (String phase : List.of("startup", "idle", "buffered", "active", "drained")) {
          for (int count :
              phase.equals("active") || phase.equals("drained")
                  ? config.concurrentRequests
                  : List.of(0)) {
            long fixed = selection == -1 ? 0 : 1000 + Integer.bitCount(selection) * 100;
            long bytes = fixed + (selection == -1 || !phase.equals("active") ? 0 : count * 24 - 12);
            // The first active request grows a persistent cache by 100 bytes.
            if (selection >= 0 && phase.equals("idle")) {
              bytes -= 100;
            }
            snapshots.add(
                Map.of(
                    "phase",
                    phase,
                    "concurrentRequests",
                    count,
                    "heapGraph",
                    Map.of("bytes", bytes, "unreadableFields", Map.of()),
                    "applicationSamples",
                    Map.of(),
                    "heapUsedBytes",
                    5000 + bytes,
                    "metaspace",
                    Map.of("usedBytes", 2000 + fixed, "committedBytes", 4000 + fixed)));
          }
        }
        Footprint.write(
            directory.resolve("selection-" + selection + "-run-" + repetition + ".json"),
            Map.of("selection", selection, "repetition", repetition, "snapshots", snapshots));
      }
    }
    Footprint.compile(directory);
    var catalogue =
        Footprint.JSON.fromJson(
            Files.readString(directory.resolve("catalogue.json")), JsonObject.class);
    assertEquals("validated", catalogue.get("status").getAsString());
    assertEquals(12, catalogue.getAsJsonArray("models").size());
    var activeHeap = catalogue.getAsJsonArray("models").get(3).getAsJsonObject();
    assertEquals(
        24,
        activeHeap
            .getAsJsonObject("marginalRepeatRanges")
            .getAsJsonObject("0")
            .get("median")
            .getAsDouble());
    assertFalse(catalogue.getAsJsonArray("accounting").isEmpty());
    for (var item : catalogue.getAsJsonArray("accounting")) {
      assertEquals(0, item.getAsJsonObject().get("unexplainedHeapBytes").getAsDouble());
    }
    // Changing only the holdout must invalidate validation without changing fitted terms.
    Path holdout = directory.resolve("selection-7-run-0.json");
    var changed = Footprint.JSON.fromJson(Files.readString(holdout), JsonObject.class);
    for (var item : changed.getAsJsonArray("snapshots")) {
      item.getAsJsonObject().getAsJsonObject("heapGraph").addProperty("bytes", 1000000);
    }
    for (int repetition = 0; repetition < 3; repetition++) {
      changed.addProperty("repetition", repetition);
      Footprint.write(directory.resolve("selection-7-run-" + repetition + ".json"), changed);
    }
    Footprint.compile(directory);
    var failed =
        Footprint.JSON.fromJson(
            Files.readString(directory.resolve("catalogue.json")), JsonObject.class);
    assertEquals("validation-failed", failed.get("status").getAsString());
    var status = failed.getAsJsonObject("metricStatus");
    assertEquals("validation-failed", status.get("heapGraphBytes").getAsString());
    assertEquals("validated", status.get("metaspaceUsedBytes").getAsString());
    assertEquals(
        catalogue.getAsJsonArray("models").get(0).getAsJsonObject().get("terms"),
        failed.getAsJsonArray("models").get(0).getAsJsonObject().get("terms"));
  }
}
