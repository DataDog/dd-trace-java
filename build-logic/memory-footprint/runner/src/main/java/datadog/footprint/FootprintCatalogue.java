package datadog.footprint;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarFile;

/** Builds the calculator inventory in a clean JVM using the packaged agent's discovery path. */
public final class FootprintCatalogue {
  private static final String TOOLING = "datadog.trace.agent.tooling.";
  private static final Map<String, String> PRODUCT_TARGETS =
      Map.of(
          "APPSEC",
          "appsec",
          "IAST",
          "iast",
          "USM",
          "usm",
          "LLMOBS",
          "llmobs",
          "FEATURE_FLAGS",
          "feature-flags");

  private record Module(
      String className, boolean enabled, boolean applicable, Set<String> targetSystems) {}

  private static final class Feature {
    final String id;
    String label;
    final String kind;
    boolean defaultEnabled;
    String stockActivation;
    final Set<String> aliases = new TreeSet<>();
    final Set<String> modulePaths = new TreeSet<>();
    final List<Module> modules = new ArrayList<>();
    final Set<String> requires = new TreeSet<>();

    Feature(String id, String label, String kind) {
      this.id = id;
      this.label = label;
      this.kind = kind;
    }

    void add(Module module) {
      String target =
          module.targetSystems.size() == 1
              ? PRODUCT_TARGETS.get(module.targetSystems.iterator().next())
              : null;
      if (target == null) {
        requires.clear();
      } else if (modules.isEmpty()) {
        requires.add(target);
      } else {
        requires.retainAll(Set.of(target));
      }
      modules.add(module);
      defaultEnabled |= module.enabled && module.applicable;
    }
  }

  static void assemble(Path agent, Path output, Path source) throws Exception {
    agent = agent.toRealPath();
    output = output.toAbsolutePath().normalize();
    source = source.toAbsolutePath().normalize();
    JsonObject reference =
        Footprint.JSON.fromJson(
            Files.readString(source.resolve("catalogue.json")), JsonObject.class);
    String id = reference.get("profileId").getAsString();
    if (!id.equals(WorkloadProfile.SPRING_MESSAGING.id)
        || reference.get("schemaVersion").getAsInt() != 3
        || reference.getAsJsonArray("models").isEmpty()) {
      throw new IllegalArgumentException("Expected a complete joint reference capture: " + source);
    }
    var provenance = reference.getAsJsonObject("provenance");
    String expectedAgent = provenance.getAsJsonObject("artifacts").get("agent.jar").getAsString();
    if (!Footprint.sha256(agent).equals(expectedAgent)) {
      throw new IllegalArgumentException("Capture requires the same agent: " + source);
    }
    Path javaHome = Path.of(provenance.getAsJsonObject("config").get("javaHome").getAsString());
    String release = provenance.get("javaReleaseSha256").getAsString();
    if (!release.equals(Footprint.sha256(javaHome.resolve("release")))) {
      throw new IllegalArgumentException(
          "The reference capture's JDK is required to read defaults");
    }

    var mapping = mapping(WorkloadProfile.named(id));
    var pending = new TreeSet<>(mapping.keySet());
    var features = readInventory(agent, javaHome);
    for (var entry : reference.getAsJsonArray("features")) {
      JsonObject feature = entry.getAsJsonObject();
      String featureId = feature.get("id").getAsString();
      if (featureId.equals("core")) continue;
      if (!pending.remove(featureId)) {
        throw new IllegalArgumentException("Unexpected joint capture control: " + featureId);
      }
      var controls = mapping.get(featureId);
      controls.forEach(control -> requireFeature(features, control));
      var packaged = requireFeature(features, controls.get(0));
      packaged.label = feature.get("label").getAsString();
      for (var alias : feature.getAsJsonArray("aliases")) {
        packaged.aliases.add(alias.getAsString());
      }
    }
    if (!pending.isEmpty()) {
      throw new IllegalArgumentException("Missing joint capture controls: " + pending);
    }
    addFixtureMetadata(source.resolve("lib"), features);
    for (var entry : reference.getAsJsonArray("captures")) {
      JsonObject capture = entry.getAsJsonObject();
      Path raw = source.resolve(capture.get("rawFile").getAsString());
      capture.addProperty("rawFile", output.getParent().relativize(raw).toString());
    }
    Files.createDirectories(output.getParent());
    Footprint.write(
        output,
        Map.of(
            "schemaVersion",
            4,
            "reference",
            reference,
            "features",
            features.values(),
            "mapping",
            mapping));
    System.out.println("Catalogue: " + output);
  }

  static Map<String, List<String>> mapping(WorkloadProfile profile) {
    var mapping = new LinkedHashMap<String, List<String>>();
    for (var feature : profile.features) {
      String id = feature.id();
      String primary =
          switch (id) {
            case "java-concurrent" -> "java_concurrent";
            case "aws-sqs" -> "sqs";
            case "aws-s3" -> "s3";
            default -> id;
          };
      var controls = new LinkedHashSet<String>();
      controls.add(primary);
      for (String flag : feature.switches()) {
        controls.add(flag.equals("aws-s3") ? "s3" : flag);
      }
      mapping.put(id, List.copyOf(controls));
    }
    return mapping;
  }

  private static Feature requireFeature(Map<String, Feature> features, String id) {
    Feature feature = features.get(id);
    if (feature == null) {
      throw new IllegalArgumentException("Capture control absent from the packaged agent: " + id);
    }
    return feature;
  }

  private static void addFixtureMetadata(Path lib, Map<String, Feature> features)
      throws IOException {
    if (!Files.isDirectory(lib)) return;
    try (var jars = Files.list(lib)) {
      for (Path jar :
          jars.filter(path -> path.toString().endsWith("-memory-footprint-fixture.jar")).toList()) {
        try (var file = new JarFile(jar.toFile())) {
          var attributes = file.getManifest().getMainAttributes();
          String module = attributes.getValue("Footprint-Module");
          String integrations = attributes.getValue("Footprint-Integrations");
          String dependencies = attributes.getValue("Footprint-Dependencies");
          if (module == null || integrations == null) {
            throw new IllegalArgumentException(
                "Fixture manifest needs a module and control IDs: " + jar);
          }
          for (String id : integrations.split(",")) {
            var feature = requireFeature(features, id.strip());
            feature.modulePaths.add(module);
            feature.aliases.add(module);
            if (dependencies != null && !dependencies.isBlank()) {
              Arrays.stream(dependencies.split(","))
                  .map(String::strip)
                  .forEach(feature.aliases::add);
            }
          }
        }
      }
    }
  }

  private static Map<String, Feature> readInventory(Path agent, Path javaHome) throws Exception {
    Path result = Files.createTempFile("footprint-inventory-", ".json");
    String classpath =
        String.join(
            File.pathSeparator,
            classpathEntry(FootprintCatalogue.class),
            classpathEntry(Gson.class),
            agent.toString());
    var builder =
        new ProcessBuilder(
                javaHome.resolve("bin/java").toString(),
                "-cp",
                classpath,
                FootprintCatalogue.class.getName(),
                result.toString())
            .inheritIO();
    builder
        .environment()
        .keySet()
        .removeIf(key ->
            key.startsWith("DD_")
                || key.startsWith("OTEL_")
                || Set.of("JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS").contains(key));
    Process process = null;
    try {
      process = builder.start();
      if (!process.waitFor(60, TimeUnit.SECONDS) || process.exitValue() != 0) {
        throw new IOException("Packaged agent inventory failed: " + agent);
      }
      var rows = new TreeMap<String, Feature>();
      for (Feature feature : Footprint.JSON.fromJson(Files.readString(result), Feature[].class)) {
        rows.put(feature.id, feature);
      }
      return rows;
    } finally {
      if (process != null && process.isAlive()) process.destroyForcibly();
      Files.deleteIfExists(result);
    }
  }

  private static String classpathEntry(Class<?> type) throws Exception {
    return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
  }

  public static void main(String[] args) throws Exception {
    var agent = Class.forName("datadog.trace.bootstrap.Agent");
    Class<?> cli = (Class<?>) agent.getMethod("installAgentCLI").invoke(null);
    ClassLoader loader = cli.getClassLoader();
    // AgentCLI initialises the matcher services that module constructors use.
    Class.forName(cli.getName(), true, loader);
    Class<?> indexType = loader.loadClass(TOOLING + "InstrumenterIndex");
    Class<?> moduleType = loader.loadClass(TOOLING + "InstrumenterModule");
    Class<?> installer = loader.loadClass(TOOLING + "AgentInstaller");
    Set<?> enabledSystems = (Set<?>) installer.getMethod("getEnabledSystems").invoke(null);
    Class<?> filterType = loader.loadClass(TOOLING + "InstrumenterModuleFilter");
    Map<String, Set<String>> targets = new TreeMap<>();
    Object filter =
        Proxy.newProxyInstance(
            loader,
            new Class<?>[] {filterType},
            (proxy, method, values) -> {
              var systems = new TreeSet<String>();
              for (Object target : (Set<?>) values[1]) systems.add(target.toString());
              targets.put((String) values[0], systems);
              return true;
            });
    var readIndex = indexType.getMethod("readIndex");
    readIndex.setAccessible(true);
    Object index = readIndex.invoke(null);
    var modules = indexType.getMethod("modules", filterType);
    modules.setAccessible(true);
    var expected = indexType.getMethod("instrumentationCount");
    expected.setAccessible(true);
    var name = moduleType.getMethod("name");
    var names = moduleType.getMethod("names");
    var isEnabled = moduleType.getMethod("isEnabled");
    var isApplicable = moduleType.getMethod("isApplicable", Set.class);
    Map<String, Feature> features = new TreeMap<>();
    int observed = 0;
    for (Object module : (Iterable<?>) modules.invoke(index, filter)) {
      String id = (String) name.invoke(module);
      var feature = features.computeIfAbsent(id, key -> new Feature(key, key, "instrumentation"));
      for (Object alias : (Iterable<?>) names.invoke(module)) {
        if (!id.equals(alias)) feature.aliases.add((String) alias);
      }
      String className = module.getClass().getName();
      feature.add(
          new Module(
              className,
              (boolean) isEnabled.invoke(module),
              (boolean) isApplicable.invoke(module, enabledSystems),
              targets.get(className)));
      observed++;
    }
    if (observed != (int) expected.invoke(index)) {
      throw new IllegalStateException(
          "Could not load every module from the packaged instrumentation index");
    }
    Class<?> configType = loader.loadClass("datadog.trace.api.Config");
    Object config = configType.getMethod("get").invoke(null);
    addProduct(features, "appsec", "AppSec", configType, config, "getAppSecActivation");
    Class<?> instrumenter = loader.loadClass("datadog.trace.api.InstrumenterConfig");
    Object settings = instrumenter.getMethod("get").invoke(null);
    addProduct(features, "iast", "IAST", instrumenter, settings, "getIastActivation");
    addProduct(features, "llmobs", "LLM Observability", instrumenter, settings, "isLlmObsEnabled");
    addProduct(
        features, "usm", "Universal Service Monitoring", instrumenter, settings, "isUsmEnabled");
    addProduct(
        features,
        "feature-flags",
        "Feature Flags",
        instrumenter,
        settings,
        "isFeatureFlaggingEnabled");
    addProduct(
        features,
        "data-streams",
        "Data Streams Monitoring",
        configType,
        config,
        "isDataStreamsEnabled");
    addProduct(
        features,
        "dynamic-instrumentation",
        "Dynamic Instrumentation",
        configType,
        config,
        "isDynamicInstrumentationEnabled");
    Files.writeString(Path.of(args[0]), new Gson().toJson(features.values()));
  }

  private static void addProduct(
      Map<String, Feature> features,
      String id,
      String label,
      Class<?> type,
      Object config,
      String method)
      throws Exception {
    Object activation = type.getMethod(method).invoke(config);
    var feature = new Feature(id, label, "product");
    if (activation instanceof Boolean enabled) {
      feature.defaultEnabled = enabled;
    } else {
      feature.stockActivation = activation.toString();
      feature.defaultEnabled = feature.stockActivation.equals("FULLY_ENABLED");
    }
    if (features.putIfAbsent(id, feature) != null) {
      throw new IllegalStateException("A product is already indexed as an instrumentation: " + id);
    }
  }
}
