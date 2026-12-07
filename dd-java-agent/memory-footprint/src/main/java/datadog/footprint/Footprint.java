package datadog.footprint;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpServer;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

/** Capture JVM measurements and compile an additive footprint catalogue. */
public final class Footprint {
  static final Gson JSON = new GsonBuilder().setPrettyPrinting().serializeNulls().create();
  static final Gson WIRE = new Gson();
  private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(120);
  private static final List<String> PHASES = List.of("startup", "idle", "buffered");
  private static final Counts IDLE = new Counts(0, 0);
  private static final int CAPTURE_AXIS_LIMIT = 64;

  record Counts(int requests, int messages) {
    static Counts read(JsonObject snapshot) {
      return new Counts(
          snapshot.get("concurrentRequests").getAsInt(),
          snapshot.has("concurrentMessages") ? snapshot.get("concurrentMessages").getAsInt() : 0);
    }
  }

  private record Endpoints(URI request, URI kafka, URI sqs) {
    List<URI> batch(Counts counts) {
      var batch = new ArrayList<URI>();
      for (int i = 0; i < counts.requests(); i++) batch.add(request);
      for (int i = 0; i < counts.messages() / 2; i++) {
        batch.add(kafka);
        batch.add(sqs);
      }
      return batch;
    }
  }

  static final class Config {
    String javaHome = System.getProperty("java.home");
    String agentJar;
    String outputDirectory;
    int repetitions = 3;
    int warmupRequests = 20;
    boolean idleHeapDump;
    String profile = "servlet-jdbc";
    List<Integer> concurrentRequests = List.of(1, 4, 8, 16, 24);
    List<Integer> calibrationRequests = List.of(4, 16);
    List<Integer> selections;

    WorkloadProfile workload() {
      var workload = WorkloadProfile.named(profile);
      if (selections == null) selections = modelSelections(workload);
      return workload;
    }

    List<Integer> modelSelections(WorkloadProfile workload) {
      if (!joint()) return workload.selections();
      return IntStream.rangeClosed(-1, workload.fullSelection())
          .filter(selection ->
              selection == -1
                  || fitsSelection(workload, selection)
                  || validationCombination(workload, selection))
          .boxed()
          .toList();
    }

    private boolean fitsSelection(WorkloadProfile workload, int selection) {
      if (!joint()) return selection != workload.fullSelection() || workload.features.size() < 3;
      var selected = workload.selected(selection);
      var web = Set.of("spring-web", "java-concurrent", "servlet", "jdbc");
      var messaging = Set.of("kafka", "aws-sqs", "aws-s3");
      if (selected.size() <= 2
          || web.containsAll(selected)
          || messaging.containsAll(selected)
          || Set.copyOf(selected).equals(Set.of("java-concurrent", "kafka", "aws-sqs"))
          || selection == workload.fullSelection()) {
        return true;
      }
      return selected.size() == workload.features.size() - 1
          && (!selected.containsAll(web) || !selected.contains("aws-s3"));
    }

    private static boolean validationCombination(WorkloadProfile workload, int selection) {
      var selected = Set.copyOf(workload.selected(selection));
      return selected.equals(Set.of("servlet", "jdbc", "aws-s3"))
          || selected.equals(Set.of("spring-web", "kafka", "aws-s3"));
    }

    boolean joint() {
      return WorkloadProfile.SPRING_MESSAGING.id.equals(profile);
    }

    List<Counts> activeCounts() {
      var points = new ArrayList<Counts>();
      var sorted = concurrentRequests.stream().sorted().toList();
      for (int count : sorted) points.add(new Counts(count, 0));
      if (joint()) {
        for (int count : sorted) points.add(new Counts(0, count));
        int lower = calibrationRequests.get(0);
        int upper = calibrationRequests.get(1);
        if (sorted.containsAll(calibrationRequests)) {
          points.add(new Counts(lower, upper));
          points.add(new Counts(upper, lower));
        }
        int maximum = sorted.get(sorted.size() - 1);
        points.add(new Counts(maximum, maximum));
      }
      return points;
    }

    void validate() {
      int maxSelection = workload().fullSelection();
      if (javaHome == null
          || javaHome.isBlank()
          || agentJar == null
          || agentJar.isBlank()
          || outputDirectory == null
          || outputDirectory.isBlank()
          || !Files.isExecutable(Path.of(javaHome, "bin", "java"))
          || !Files.isExecutable(Path.of(javaHome, "bin", "jcmd"))
          || !Files.isRegularFile(Path.of(agentJar))) {
        throw new IllegalArgumentException("Expected javaHome, agentJar and outputDirectory");
      }
      if (repetitions < 1 || repetitions > 10 || warmupRequests < 1 || warmupRequests > 1000) {
        throw new IllegalArgumentException(
            "Expected 1..10 repetitions and 1..1000 warmup requests");
      }
      if (concurrentRequests == null
          || concurrentRequests.isEmpty()
          || (!joint() && !concurrentRequests.contains(1))
          || concurrentRequests.stream()
              .anyMatch(
                  n -> n == null || n < 1 || n > CAPTURE_AXIS_LIMIT || (joint() && n % 2 != 0))
          || concurrentRequests.stream().distinct().count() != concurrentRequests.size()
          || selections == null
          || selections.isEmpty()
          || selections.stream().anyMatch(n -> n == null || n < -1 || n > maxSelection)
          || selections.stream().distinct().count() != selections.size()) {
        throw new IllegalArgumentException(
            "Expected unique selections -1.."
                + maxSelection
                + " and "
                + (joint() ? "even counts 2..64" : "counts 1..64 including 1"));
      }
      if (calibrationRequests == null
          || calibrationRequests.size() != 2
          || calibrationRequests.stream()
              .anyMatch(n -> n == null || n < 1 || n > CAPTURE_AXIS_LIMIT)
          || calibrationRequests.get(0) >= calibrationRequests.get(1)) {
        throw new IllegalArgumentException("Expected two increasing calibration counts in 1..64");
      }
    }
  }

  public static void main(String[] arguments) throws Exception {
    if (arguments.length == 4 && arguments[0].equals("assemble")) {
      FootprintCatalogue.assemble(
          Path.of(arguments[1]), Path.of(arguments[2]), Path.of(arguments[3]));
      return;
    }
    if (arguments.length == 3 && arguments[0].equals("capture-reference")) {
      captureReference(Path.of(arguments[1]), Path.of(arguments[2]).toAbsolutePath().normalize());
      return;
    }
    if (arguments.length != 2
        || !List.of("capture", "resume", "catalogue").contains(arguments[0])) {
      throw new IllegalArgumentException(
          "Usage: Footprint capture <config.json> | resume <run-directory> | catalogue"
              + " <run-directory>"
              + " | capture-reference <config.json> <run-directory>"
              + " | assemble <agent.jar> <catalogue.json> <reference-run>");
    }
    String operation = arguments[0];
    Path input = Path.of(arguments[1]);
    Config config = null;
    Path output = input.toAbsolutePath().normalize();
    if (operation.equals("capture")) {
      config = JSON.fromJson(Files.readString(input), Config.class);
      String builtAgent = System.getenv("FOOTPRINT_AGENT_JAR");
      if (builtAgent != null && !builtAgent.isBlank()) {
        config.agentJar = builtAgent;
      }
      if (config.outputDirectory == null) {
        config.outputDirectory = System.getenv("FOOTPRINT_RUN_DIRECTORY");
      }
      config.validate();
      output = Path.of(config.outputDirectory).toAbsolutePath().normalize();
      Files.createDirectories(output.getParent());
      Files.createDirectory(output);
    } else {
      output = input.toRealPath();
    }
    if (operation.equals("resume")
        && !Path.of(Footprint.class.getProtectionDomain().getCodeSource().getLocation().toURI())
            .toRealPath()
            .equals(output.resolve("probe.jar"))) {
      runFrozen(output);
      return;
    }
    try (var lockFile =
            FileChannel.open(
                output.resolve("capture.lock"),
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE);
        var lock = lockFile.tryLock()) {
      if (lock == null) {
        throw new IllegalStateException("Another command is using " + output);
      }
      if (config != null) {
        initialise(output, config);
      }
      if (operation.equals("catalogue")) {
        compile(output);
      } else {
        captureRemaining(output);
      }
    }
  }

  private static void captureReference(Path configuration, Path output) throws Exception {
    Config config = JSON.fromJson(Files.readString(configuration), Config.class);
    String agent = System.getenv("FOOTPRINT_AGENT_JAR");
    if (agent != null && !agent.isBlank()) config.agentJar = agent;
    config.outputDirectory = output.toString();
    config.validate();

    Map<String, String> inputs = new TreeMap<>();
    inputs.put("configuration", sha256(configuration));
    inputs.put("agent", sha256(Path.of(config.agentJar)));
    inputs.put("runner", sha256(runnerJar()));
    inputs.put("jdk", sha256(Path.of(config.javaHome, "release")));
    for (Path jar : dependencyJars()) {
      String name = "lib/" + jar.getFileName();
      if (inputs.putIfAbsent(name, sha256(jar)) != null) {
        throw new IOException("Multiple capture dependencies named " + name);
      }
    }

    Files.createDirectories(output.getParent());
    Path referenceLock = output.resolveSibling(output.getFileName() + ".lock");
    try (var lockFile =
            FileChannel.open(referenceLock, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        var lock = lockFile.tryLock()) {
      if (lock == null) throw new IOException("Another command is using " + output);
      if (Files.notExists(output.resolve("run.json"))) {
        // Gradle creates the declared output directory before running the capture.
        if (Files.isDirectory(output)) {
          try (var files = Files.list(output)) {
            if (files.findAny().isPresent()) {
              throw new IOException("Capture directory has files but no manifest: " + output);
            }
          }
        }
        Path staging = Files.createTempDirectory(output.getParent(), ".footprint-reference-");
        try {
          initialise(staging, config);
          JsonObject run = readRun(staging);
          run.add("referenceInputs", WIRE.toJsonTree(inputs));
          write(staging.resolve("run.json"), run);
          Files.move(
              staging, output, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
          if (Files.exists(staging)) {
            try (var paths = Files.walk(staging)) {
              for (Path file : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(file);
              }
            }
          }
        }
      } else if (!WIRE.toJsonTree(inputs).equals(readRun(output).get("referenceInputs"))) {
        throw new IOException(
            "Capture inputs changed for " + output + ". Choose a new memoryFootprintRunDirectory.");
      }
      runFrozen(output);
    }
  }

  private static Path runnerJar() throws Exception {
    return Path.of(Footprint.class.getProtectionDomain().getCodeSource().getLocation().toURI())
        .toRealPath();
  }

  private static List<Path> dependencyJars() throws Exception {
    Path runner = runnerJar();
    var jars = new LinkedHashSet<Path>();
    for (String entry :
        System.getProperty("java.class.path").split(Pattern.quote(File.pathSeparator))) {
      Path source = Path.of(entry).toRealPath();
      if (!source.equals(runner) && Files.isRegularFile(source)) jars.add(source);
    }
    String fixtures = System.getenv("FOOTPRINT_FIXTURE_JARS");
    if (fixtures != null && !fixtures.isBlank()) {
      for (String entry : fixtures.split(Pattern.quote(File.pathSeparator))) {
        jars.add(Path.of(entry).toRealPath());
      }
    }
    return List.copyOf(jars);
  }

  private static void initialise(Path output, Config config) throws Exception {
    config.javaHome = Path.of(config.javaHome).toRealPath().toString();
    Path agent = Files.copy(Path.of(config.agentJar), output.resolve("agent.jar"));
    Path lib = Files.createDirectory(output.resolve("lib"));
    List<String> dependencies = new ArrayList<>();
    for (Path source : dependencyJars()) {
      Files.copy(source, lib.resolve(source.getFileName()));
      dependencies.add("lib/" + source.getFileName());
    }
    Path probe = packageProbe(output.resolve("probe.jar"), dependencies);
    Map<String, String> artifacts = new TreeMap<>();
    for (String dependency : dependencies) {
      artifacts.put(dependency, sha256(output.resolve(dependency)));
    }
    artifacts.put("agent.jar", sha256(agent));
    artifacts.put("probe.jar", sha256(probe));
    Map<String, Object> provenance = new LinkedHashMap<>();
    provenance.put("runVersion", 2);
    provenance.put("workload", config.workload().workload);
    provenance.put("createdAt", Instant.now().toString());
    try (JarFile jar = new JarFile(agent.toFile())) {
      var metadata = jar.getManifest().getMainAttributes();
      provenance.put("agentVersion", metadata.getValue("Implementation-Version"));
      var version = jar.getJarEntry("dd-java-agent.version");
      if (version != null) {
        try (var input = jar.getInputStream(version)) {
          provenance.put(
              "agentBuild", new String(input.readAllBytes(), StandardCharsets.UTF_8).strip());
        }
      }
    }
    provenance.put("artifacts", artifacts);
    provenance.put("javaReleaseSha256", sha256(Path.of(config.javaHome, "release")));
    provenance.put("config", config);
    write(output.resolve("run.json"), provenance);
  }

  private static JsonObject readRun(Path output) throws IOException {
    JsonObject run = WIRE.fromJson(Files.readString(output.resolve("run.json")), JsonObject.class);
    if (!run.has("runVersion") || run.get("runVersion").getAsInt() != 2) {
      throw new IllegalArgumentException("Unsupported capture manifest in " + output);
    }
    return run;
  }

  private static void verifyArtifacts(Path output, JsonObject run, Config config) throws Exception {
    for (var artifact : run.getAsJsonObject("artifacts").entrySet()) {
      Path file = output.resolve(artifact.getKey());
      if (!artifact.getValue().getAsString().equals(sha256(file))) {
        throw new IOException("Frozen artifact changed: " + file);
      }
    }
    if (!run.get("javaReleaseSha256")
        .getAsString()
        .equals(sha256(Path.of(config.javaHome, "release")))) {
      throw new IOException("JDK release changed: " + config.javaHome);
    }
  }

  private static void runFrozen(Path output) throws Exception {
    JsonObject run = readRun(output);
    Config config = WIRE.fromJson(run.get("config"), Config.class);
    verifyArtifacts(output, run, config);
    // Continue with the runner bundled alongside the original probe and fixture.
    Process continuation =
        new ProcessBuilder(
                Path.of(config.javaHome, "bin", "java").toString(),
                "-cp",
                output.resolve("probe.jar").toString(),
                Footprint.class.getName(),
                "resume",
                output.toString())
            .inheritIO()
            .start();
    Thread cleanup = new Thread(continuation::destroy, "footprint-resume-cleanup");
    Runtime.getRuntime().addShutdownHook(cleanup);
    try {
      if (continuation.waitFor() != 0) {
        throw new IOException("Frozen capture runner failed for " + output);
      }
    } finally {
      continuation.destroy();
      Runtime.getRuntime().removeShutdownHook(cleanup);
    }
  }

  private static void captureRemaining(Path output) throws Exception {
    JsonObject run = readRun(output);
    Config config = WIRE.fromJson(run.get("config"), Config.class);
    verifyArtifacts(output, run, config);
    Path probe = output.resolve("probe.jar");
    config.agentJar = output.resolve("agent.jar").toString();
    var workload = config.workload();
    boolean pending =
        config.selections.stream()
            .anyMatch(selection ->
                java.util.stream.IntStream.range(0, config.repetitions)
                    .anyMatch(repetition ->
                        !Files.exists(
                            output.resolve(
                                "selection-" + selection + "-run-" + repetition + ".json"))));
    try (var broker =
        pending && workload.usesKafka()
            ? new FootprintKafkaBroker(
                config.javaHome, probe, Files.createTempDirectory(output, "broker-"))
            : null) {
      for (int selection : config.selections) {
        for (int repetition = 0; repetition < config.repetitions; repetition++) {
          String id = "selection-" + selection + "-run-" + repetition;
          Path completed = output.resolve(id + ".json");
          if (Files.exists(completed)) {
            System.out.println("Reusing " + id);
            continue;
          }
          System.out.println("Capturing " + id);
          JsonObject capture =
              capture(
                  config,
                  selection,
                  probe,
                  output.resolve(id),
                  broker == null ? "" : broker.address);
          capture.addProperty("selection", selection);
          capture.addProperty("repetition", repetition);
          write(completed, capture);
        }
      }
    }
    compile(output);
  }

  private static JsonObject capture(
      Config config, int selection, Path probe, Path prefix, String broker) throws Exception {
    var profile = config.workload();
    int maximum =
        config.concurrentRequests.stream().mapToInt(Integer::intValue).max().orElseThrow();
    String token = UUID.randomUUID().toString();
    var workers = Executors.newFixedThreadPool(Math.max(40, maximum));
    HttpClient client =
        HttpClient.newBuilder()
            .executor(workers)
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(15))
            .build();
    try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        Sink sink = new Sink()) {
      listener.setSoTimeout(120_000);
      List<String> arguments = new ArrayList<>();
      arguments.add(Path.of(config.javaHome, "bin", "java").toString());
      arguments.addAll(
          List.of(
              "-Xms512m",
              "-Xmx512m",
              "-XX:+UseG1GC",
              "-Xshare:off",
              "-XX:+UseCompressedOops",
              "-XX:+UseCompressedClassPointers",
              "-XX:ObjectAlignmentInBytes=8",
              "-XX:ActiveProcessorCount=2",
              "--add-opens=java.base/java.lang=ALL-UNNAMED",
              "--add-opens=java.base/java.util.regex=ALL-UNNAMED",
              "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED",
              "-Djol.skipHotspotSAAttach=true",
              "-Dfootprint.agent=" + (selection >= 0),
              "-Dfootprint.profile=" + profile.id,
              "-Dfootprint.maxConcurrency=" + maximum,
              "-Dfootprint.kafka=" + broker));
      Map<String, String> properties = properties(profile, selection, sink.port());
      properties.forEach((key, value) -> arguments.add("-D" + key + "=" + value));
      if (selection >= 0) {
        arguments.add("-javaagent:" + Path.of(config.agentJar).toAbsolutePath());
      }
      arguments.add("-javaagent:" + probe + "=" + listener.getLocalPort() + ":" + token);
      arguments.addAll(
          List.of("-cp", probe.toString(), FootprintWorkload.class.getName(), prefix + "-tomcat"));
      ProcessBuilder builder = new ProcessBuilder(arguments);
      builder
          .environment()
          .keySet()
          .removeIf(key ->
              key.startsWith("DD_")
                  || key.startsWith("OTEL_")
                  || List.of("JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS")
                      .contains(key));
      builder.redirectErrorStream(true).redirectOutput(Path.of(prefix + ".log").toFile());
      Process process = builder.start();
      Thread cleanup = new Thread(process::destroy, "footprint-process-cleanup");
      Runtime.getRuntime().addShutdownHook(cleanup);
      try (Socket connection = listener.accept();
          Channel channel = new Channel(connection)) {
        connection.setSoTimeout(180_000);
        JsonObject hello = channel.receive();
        if (!token.equals(hello.get("token").getAsString())) {
          throw new IOException("Unexpected probe handshake");
        }
        var ready = channel.send("ready");
        int port = ready.get("applicationPort").getAsInt();
        URI work = URI.create("http://127.0.0.1:" + port + "/footprint/work?value=1");
        String messageDriver =
            config.joint() ? "http://127.0.0.1:" + ready.get("messagesPort").getAsInt() : "";
        var endpoints =
            new Endpoints(
                work,
                URI.create(messageDriver + "/kafka?value=1"),
                URI.create(messageDriver + "/sqs?value=1"));
        JsonObject result = new JsonObject();
        result.add("configuredProperties", WIRE.toJsonTree(properties));
        result.add(
            "profile",
            channel.send(Map.of("op", "initialise", "takeSnapshot", !config.idleHeapDump)));
        if (selection >= 0) {
          verifyEffectiveConfig(
              result.getAsJsonObject("profile").getAsJsonObject("effectiveConfig"),
              profile,
              selection);
        }
        if (!result
            .getAsJsonObject("profile")
            .get("java.runtime.version")
            .getAsString()
            .startsWith("17.")) {
          throw new IllegalArgumentException("The pilot requires HotSpot JDK 17");
        }
        JsonArray snapshots = new JsonArray();
        result.add("snapshots", snapshots);
        if (!config.idleHeapDump) {
          snapshots.add(snapshot(channel, config, process.pid(), prefix, "startup", IDLE));
        }
        for (int i = 0; i < config.warmupRequests; i++) {
          get(client, work);
        }
        if (config.joint()) {
          get(client, endpoints.kafka());
          get(client, endpoints.sqs());
        }
        batch(
            client,
            endpoints.batch(new Counts(maximum, config.joint() ? maximum : 0)),
            channel,
            () -> {});
        settle(client, work, channel);
        if (config.idleHeapDump) {
          dump(channel, Path.of(prefix + "-idle-before-probe.hprof"), false);
        }
        JsonObject idle = snapshot(channel, config, process.pid(), prefix, "idle", IDLE);
        verifyInstrumentations(idle.getAsJsonObject("instrumentations"), profile, selection);
        if (config.idleHeapDump) {
          idle.add("heapDump", dump(channel, Path.of(prefix + "-idle.hprof"), true));
          snapshots.add(idle);
          return result;
        }
        snapshots.add(idle);
        for (Counts counts : config.activeCounts()) {
          batch(
              client,
              endpoints.batch(counts),
              channel,
              () -> {
                var active = snapshot(channel, config, process.pid(), prefix, "active", counts);
                verifyHeldTraffic(profile, selection, counts, active.getAsJsonObject("liveCounts"));
                snapshots.add(active);
              });
          settle(client, work, channel);
          snapshots.add(snapshot(channel, config, process.pid(), prefix, "drained", counts));
        }
        if (selection >= 0) {
          sink.block();
        }
        try {
          // shortcut: buffering fixes the workload; vary occupancy before fitting queue costs.
          for (int i = 0; i < config.warmupRequests; i++) {
            get(client, work);
          }
          if (selection >= 0) {
            channel.send("beginExport");
          }
          boolean blocked = selection >= 0 && sink.awaitPayload();
          if (selection >= 0 && !blocked) {
            throw new IOException(
                "Trace export did not reach local intake; inspect " + prefix + ".log");
          }
          JsonObject buffered = snapshot(channel, config, process.pid(), prefix, "buffered", IDLE);
          buffered.addProperty("exportBlocked", blocked);
          buffered.addProperty("blockedWirePayloadBytes", blocked ? sink.payloadBytes : 0);
          snapshots.add(buffered);
        } finally {
          sink.release();
        }
        return result;
      } finally {
        process.destroy();
        if (!process.waitFor(10, TimeUnit.SECONDS)) {
          process.destroyForcibly();
          process.waitFor(10, TimeUnit.SECONDS);
        }
        Runtime.getRuntime().removeShutdownHook(cleanup);
      }
    } finally {
      workers.shutdownNow();
      workers.awaitTermination(5, TimeUnit.SECONDS);
    }
  }

  static Map<String, String> properties(WorkloadProfile profile, int selection, int agentPort) {
    Map<String, String> properties = new TreeMap<>();
    properties.put("dd.service", "footprint-pilot");
    properties.put("dd.trace.enabled", "true");
    properties.put("dd.trace.sample.rate", "1");
    properties.put("dd.trace.flush.interval", "0");
    properties.put("dd.trace.agent.url", "http://127.0.0.1:" + agentPort);
    properties.put("dd.trace.agent.timeout", "60");
    properties.put("dd.integrations.enabled", "false");
    properties.put(
        "dd.iast.enabled",
        Boolean.toString(profile.selected(Math.max(0, selection)).contains("iast")));
    properties.put("dd.iast.request-sampling", "100");
    properties.put("dd.iast.max-concurrent-requests", "32");
    profile.configure(properties, selection);
    for (String product :
        List.of(
            "appsec",
            "profiling",
            "jmxfetch",
            "remote_configuration",
            "remote_config",
            "instrumentation.telemetry",
            "dynamic.instrumentation",
            "dynamic.instrumentation.source.file.tracking",
            "llmobs",
            "feature.flags",
            "crashtracking",
            "usm",
            "cws",
            "civisibility",
            "data.streams")) {
      properties.put("dd." + product + ".enabled", "false");
    }
    return properties;
  }

  static void verifyEffectiveConfig(JsonObject effective, WorkloadProfile profile, int selection) {
    Map<String, String> expected = new TreeMap<>();
    expected.put("InstrumenterConfig.isTraceEnabled", "true");
    expected.put(
        "InstrumenterConfig.getIastActivation",
        profile.selected(selection).contains("iast") ? "FULLY_ENABLED" : "FULLY_DISABLED");
    expected.put("InstrumenterConfig.getAppSecActivation", "FULLY_DISABLED");
    expected.put("Config.getTraceFlushIntervalSeconds", "0.0");
    for (String getter :
        List.of("isFeatureFlaggingEnabled", "isTelemetryEnabled", "isProfilingEnabled")) {
      expected.put("InstrumenterConfig." + getter, "false");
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
      expected.put("Config." + getter, "false");
    }
    for (var entry : expected.entrySet()) {
      if (!effective.has(entry.getKey())
          || !effective.get(entry.getKey()).getAsString().equals(entry.getValue())) {
        throw new IllegalStateException(
            "Unexpected effective configuration "
                + entry.getKey()
                + ": "
                + effective.get(entry.getKey()));
      }
    }
  }

  static void verifyInstrumentations(JsonObject state, WorkloadProfile profile, int selection) {
    List<String> applied = new ArrayList<>();
    for (var entry : state.getAsJsonArray("modules")) {
      JsonObject module = entry.getAsJsonObject();
      if (!module.getAsJsonArray("appliedLoaders").isEmpty()) {
        applied.add(module.get("class").getAsString());
      }
    }
    var selected = selection < 0 ? List.<String>of() : profile.selected(selection);
    for (var feature : profile.features) {
      if (feature.module() != null
          && applied.stream().anyMatch(type -> type.endsWith("." + feature.module()))
              != selected.contains(feature.id())) {
        throw new IllegalStateException(
            "Unexpected application of "
                + feature.module()
                + " for "
                + profile.id
                + " selection "
                + selection
                + ": "
                + applied);
      }
    }
  }

  @FunctionalInterface
  private interface CheckedAction {
    void run() throws Exception;
  }

  private static void verifyHeldTraffic(
      WorkloadProfile profile, int selection, Counts counts, JsonObject live) {
    int count = counts.requests();
    if (profile == WorkloadProfile.SPRING_MESSAGING) {
      var enabled = profile.selected(Math.max(0, selection));
      int kafka = enabled.contains("kafka") ? counts.messages() / 2 : 0;
      int sqs = enabled.contains("aws-sqs") ? counts.messages() / 2 : 0;
      if (live.get("KafkaProducerCallback").getAsInt() != kafka
          || live.get("sqsRequestContexts").getAsInt() != sqs
          || live.get("s3RequestContexts").getAsInt() != (enabled.contains("aws-sqs") ? count : 0)
          || live.get("jdbcRequests").getAsInt() != count
          || live.get("executorSpans").getAsInt()
              != (enabled.contains("java-concurrent") ? count : 0)
          || live.get("DDSpan").getAsInt()
              < (selection >= 0
                  ? count + kafka + sqs + live.get("s3RequestContexts").getAsInt()
                  : 0)) {
        throw new IllegalStateException(
            "Unexpected request, executor or message state at " + counts + ": " + live);
      }
    }
  }

  private static JsonObject dump(Channel channel, Path path, boolean mark) throws Exception {
    Files.deleteIfExists(path);
    JsonObject result =
        channel.send(Map.of("op", "heapDump", "path", path.toString(), "mark", mark));
    result.addProperty("file", path.getFileName().toString());
    return result;
  }

  private static void settle(HttpClient client, URI work, Channel channel) throws Exception {
    channel.send("flush");
    // Single-trace exports release spare chunks retained from the preceding batch.
    for (int i = 0; i < 5; i++) {
      get(client, work);
      channel.send("flush");
    }
  }

  private static void batch(HttpClient client, List<URI> batch, Channel channel, CheckedAction held)
      throws Exception {
    channel.send(Map.of("op", "prepare", "count", batch.size()));
    List<CompletableFuture<HttpResponse<String>>> requests = new ArrayList<>();
    try {
      for (URI work : batch) {
        requests.add(
            client.sendAsync(
                HttpRequest.newBuilder(URI.create(work + "&hold=true"))
                    .timeout(HTTP_TIMEOUT)
                    .build(),
                HttpResponse.BodyHandlers.ofString()));
      }
      try {
        channel.send("await");
      } catch (IOException gateFailure) {
        for (int i = 0; i < requests.size(); i++) {
          var request = requests.get(i);
          if (request.isDone()) {
            try {
              check(request.join());
            } catch (IOException | RuntimeException requestFailure) {
              gateFailure.addSuppressed(new IOException("Request " + batch.get(i), requestFailure));
            }
          }
        }
        throw gateFailure;
      }
      held.run();
    } finally {
      channel.send("release");
    }
    for (var request : requests) {
      check(request.get(120, TimeUnit.SECONDS));
    }
  }

  private static JsonObject snapshot(
      Channel channel, Config config, long pid, Path prefix, String phase, Counts counts)
      throws Exception {
    JsonObject result = channel.send("snapshot");
    result.addProperty("phase", phase);
    result.addProperty("concurrentRequests", counts.requests());
    if (config.joint()) result.addProperty("concurrentMessages", counts.messages());
    String metaspace =
        command(
            List.of(
                Path.of(config.javaHome, "bin", "jcmd").toString(),
                Long.toString(pid),
                "VM.metaspace",
                "scale=1"));
    String suffix =
        config.joint()
            ? counts.requests() + "-" + counts.messages()
            : Integer.toString(counts.requests());
    Path raw = Path.of(prefix + "-" + phase + "-" + suffix + ".metaspace.txt");
    Files.writeString(raw, metaspace);
    result.add("metaspace", parseMetaspace(metaspace));
    result.addProperty("metaspaceLog", raw.getFileName().toString());
    return result;
  }

  static JsonObject parseMetaspace(String output) {
    // scale=1 prints B; the Both row already includes compressed class space.
    Pattern row =
        Pattern.compile("(?m)^\\s*Both:\\s*[0-9]+ chunks,.*?([0-9]+) bytes \\([^)]*\\) used");
    var match = row.matcher(output);
    var space =
        Pattern.compile(
                "(?m)^\\s*Both:\\s*([0-9]+) bytes reserved,\\s*([0-9]+) bytes \\([^)]*\\)"
                    + " committed")
            .matcher(output);
    if (!match.find() || !space.find()) {
      throw new IllegalArgumentException(
          "Unrecognised JDK 17 VM.metaspace output; inspect raw log");
    }
    JsonObject result = new JsonObject();
    result.addProperty("usedBytes", Long.parseLong(match.group(1)));
    result.addProperty("committedBytes", Long.parseLong(space.group(2)));
    result.addProperty("reservedBytes", Long.parseLong(space.group(1)));
    result.addProperty("method", "jcmd VM.metaspace scale=1; Both includes class space");
    return result;
  }

  private static void get(HttpClient client, URI uri) throws Exception {
    check(
        client.send(
            HttpRequest.newBuilder(uri).timeout(HTTP_TIMEOUT).build(),
            HttpResponse.BodyHandlers.ofString()));
  }

  private static void check(HttpResponse<String> response) throws IOException {
    if (response.statusCode() != 200 || !response.body().strip().equals("1")) {
      throw new IOException(
          "Workload failed: HTTP " + response.statusCode() + " " + response.body());
    }
  }

  private static final class Channel implements AutoCloseable {
    private final BufferedReader input;
    private final PrintWriter output;

    Channel(Socket connection) throws IOException {
      input =
          new BufferedReader(
              new InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8));
      output = new PrintWriter(connection.getOutputStream(), true, StandardCharsets.UTF_8);
    }

    JsonObject receive() throws IOException {
      String line = input.readLine();
      if (line == null) {
        throw new IOException("Probe disconnected; inspect capture .log");
      }
      JsonObject result = WIRE.fromJson(line, JsonObject.class);
      if (result.has("error")) {
        throw new IOException("Probe failed: " + result.get("error").getAsString());
      }
      return result;
    }

    JsonObject send(String operation) throws IOException {
      return send(Map.of("op", operation));
    }

    JsonObject send(Map<String, ?> command) throws IOException {
      output.println(WIRE.toJson(command));
      return receive();
    }

    @Override
    public void close() throws IOException {
      output.close();
      input.close();
    }
  }

  private static final class Sink implements AutoCloseable {
    private final HttpServer server;
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private volatile CountDownLatch blocked;
    private volatile CountDownLatch release;
    private volatile int payloadBytes;

    Sink() throws IOException {
      server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      server.setExecutor(executor);
      server.createContext(
          "/",
          exchange -> {
            try (exchange) {
              byte[] payload = exchange.getRequestBody().readNBytes(8 * 1024 * 1024 + 1);
              if (payload.length > 8 * 1024 * 1024) {
                exchange.sendResponseHeaders(413, -1);
                return;
              }
              if (exchange.getRequestURI().getPath().endsWith("/traces")) {
                CountDownLatch waiting = release;
                if (waiting != null) {
                  payloadBytes = payload.length;
                  blocked.countDown();
                  try {
                    waiting.await(60, TimeUnit.SECONDS);
                  } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                  }
                }
              }
              byte[] response =
                  (exchange.getRequestURI().getPath().equals("/info")
                          ? "{\"version\":\"7.99.0\",\"endpoints\":[\"/v0.4/traces\"]}"
                          : "{}")
                      .getBytes(StandardCharsets.UTF_8);
              exchange.getResponseHeaders().add("Content-Type", "application/json");
              exchange.sendResponseHeaders(200, response.length);
              exchange.getResponseBody().write(response);
            }
          });
      server.start();
    }

    int port() {
      return server.getAddress().getPort();
    }

    void block() {
      blocked = new CountDownLatch(1);
      release = new CountDownLatch(1);
    }

    boolean awaitPayload() throws InterruptedException {
      return blocked.await(5, TimeUnit.SECONDS);
    }

    void release() {
      CountDownLatch waiting = release;
      release = null;
      if (waiting != null) {
        waiting.countDown();
      }
    }

    @Override
    public void close() {
      release();
      server.stop(0);
      executor.shutdownNow();
    }
  }

  private static Path packageProbe(Path destination, List<String> dependencies) throws Exception {
    Manifest manifest = new Manifest();
    Attributes attributes = manifest.getMainAttributes();
    attributes.putValue("Manifest-Version", "1.0");
    attributes.putValue("Premain-Class", FootprintProbe.class.getName());
    attributes.putValue("Class-Path", String.join(" ", dependencies));
    Path classes =
        Path.of(Footprint.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    try (JarOutputStream output =
        new JarOutputStream(Files.newOutputStream(destination), manifest)) {
      if (Files.isDirectory(classes)) {
        try (var entries = Files.walk(classes.resolve("datadog/footprint"))) {
          for (Path entry :
              entries.filter(file -> file.toString().endsWith(".class")).sorted().toList()) {
            output.putNextEntry(
                new JarEntry(classes.relativize(entry).toString().replace('\\', '/')));
            Files.copy(entry, output);
            output.closeEntry();
          }
        }
      } else {
        try (JarFile jar = new JarFile(classes.toFile())) {
          for (JarEntry entry :
              jar.stream()
                  .filter(file ->
                      file.getName().startsWith("datadog/footprint/")
                          && file.getName().endsWith(".class"))
                  .toList()) {
            output.putNextEntry(new JarEntry(entry.getName()));
            try (var input = jar.getInputStream(entry)) {
              input.transferTo(output);
            }
            output.closeEntry();
          }
        }
      }
    }
    return destination;
  }

  static String command(List<String> arguments) throws Exception {
    Path log = Files.createTempFile("footprint-command-", ".log");
    Process process =
        new ProcessBuilder(arguments)
            .redirectErrorStream(true)
            .redirectOutput(log.toFile())
            .start();
    try {
      if (!process.waitFor(60, TimeUnit.SECONDS)) {
        throw new IOException("Command timed out: " + arguments);
      }
      String output = Files.readString(log);
      if (process.exitValue() != 0) {
        throw new IOException("Command failed: " + arguments + "\n" + output);
      }
      return output;
    } finally {
      process.destroyForcibly();
      Files.deleteIfExists(log);
    }
  }

  static String sha256(Path path) throws Exception {
    MessageDigest digest = MessageDigest.getInstance("SHA-256");
    try (var input = Files.newInputStream(path)) {
      byte[] bytes = new byte[64 * 1024];
      int count;
      while ((count = input.read(bytes)) != -1) {
        digest.update(bytes, 0, count);
      }
    }
    return HexFormat.of().formatHex(digest.digest());
  }

  static void write(Path path, Object value) throws IOException {
    Path partial = path.resolveSibling(path.getFileName() + "." + UUID.randomUUID() + ".partial");
    try {
      Files.writeString(partial, JSON.toJson(value) + "\n", StandardCharsets.UTF_8);
      Files.move(
          partial, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } finally {
      Files.deleteIfExists(partial);
    }
  }

  static void compile(Path directory) throws Exception {
    JsonObject run = readRun(directory);
    Config config = WIRE.fromJson(run.get("config"), Config.class);
    WorkloadProfile profile = config.workload();
    List<JsonObject> captures = new ArrayList<>();
    for (int selection : config.selections) {
      for (int repetition = 0; repetition < config.repetitions; repetition++) {
        captures.add(
            WIRE.fromJson(
                Files.readString(
                    directory.resolve("selection-" + selection + "-run-" + repetition + ".json")),
                JsonObject.class));
      }
    }
    JsonObject catalogue = new JsonObject();
    catalogue.addProperty("schemaVersion", config.joint() ? 3 : 1);
    catalogue.addProperty("profileId", profile.id);
    catalogue.addProperty("profileLabel", profile.label);
    catalogue.add("provenance", run);
    catalogue.add("features", WIRE.toJsonTree(profile.optionMetadata()));
    JsonArray summaries = new JsonArray();
    for (JsonObject capture : captures) {
      JsonObject summary = capture.deepCopy();
      summary.addProperty(
          "rawFile",
          "selection-"
              + capture.get("selection").getAsInt()
              + "-run-"
              + capture.get("repetition").getAsInt()
              + ".json");
      for (var value : summary.getAsJsonArray("snapshots")) {
        JsonObject snapshot = value.getAsJsonObject();
        if (snapshot.has("instrumentations")) {
          summary.add("instrumentations", snapshot.remove("instrumentations"));
        }
        JsonObject graph = snapshot.getAsJsonObject("heapGraph");
        graph.remove("classes");
        graph.remove("classCounts");
        graph.remove("largeByteArraysByOwner");
        if (graph.has("boundaries")) {
          graph.addProperty("boundaryTypes", graph.remove("boundaries").getAsJsonObject().size());
        }
      }
      summaries.add(summary);
    }
    catalogue.add("captures", summaries);
    List<String> exclusions =
        List.of(
            "native allocations other than metaspace",
            "code cache",
            "thread stacks",
            "RSS",
            "GC retained size",
            "true startup peak",
            "application graphs beyond sampled injected fields",
            "unseen JVM and library profiles");
    catalogue.add(
        "coverage",
        WIRE.toJsonTree(
            Map.of(
                "exclusions",
                exclusions,
                "concurrentRequests",
                config.concurrentRequests,
                "calibrationRequests",
                config.calibrationRequests,
                "spanTopology",
                profile.workload,
                "boundaries",
                "Thread, ThreadGroup, Class and ClassLoader are shallow; weak referents and"
                    + " application graphs are excluded. Existing agent class reflection caches"
                    + " and agent-loader fields are explicitly rooted",
                "input",
                Map.of(
                    "id",
                    profile.basis,
                    "label",
                    "Concurrent in-flight " + profile.traffic,
                    "traffic",
                    profile.traffic),
                "exportRequests",
                config.warmupRequests)));
    if (config.joint()) {
      var coverage = catalogue.getAsJsonObject("coverage");
      var supportedCounts = new ArrayList<Integer>();
      supportedCounts.add(0);
      supportedCounts.addAll(config.concurrentRequests.stream().sorted().toList());
      coverage.add(
          "inputs",
          WIRE.toJsonTree(
              List.of(
                  Map.of(
                      "id",
                      "liveRequests",
                      "label",
                      "Concurrent in-flight requests",
                      "traffic",
                      "requests",
                      "counts",
                      supportedCounts,
                      "step",
                      1),
                  Map.of(
                      "id",
                      "liveMessages",
                      "label",
                      "Concurrent in-flight messages (50/50 Kafka/SQS)",
                      "traffic",
                      "messages",
                      "counts",
                      supportedCounts,
                      "step",
                      2))));
      coverage.add("activeCounts", WIRE.toJsonTree(config.activeCounts()));
    }
    JsonArray models = new JsonArray();
    catalogue.add("models", models);
    boolean complete =
        !config.idleHeapDump
            && config.selections.containsAll(config.modelSelections(profile))
            && config.concurrentRequests.containsAll(config.calibrationRequests)
            && config.concurrentRequests.size() > config.calibrationRequests.size();
    boolean readable =
        captures.stream()
            .allMatch(capture -> {
              for (var value : capture.getAsJsonArray("snapshots")) {
                if (value
                        .getAsJsonObject()
                        .getAsJsonObject("heapGraph")
                        .getAsJsonObject("unreadableFields")
                        .size()
                    != 0) {
                  return false;
                }
              }
              return true;
            });
    catalogue.addProperty("heapFieldsReadable", readable);
    if (complete) {
      for (String metric :
          List.of("heapGraphBytes", "metaspaceUsedBytes", "metaspaceCommittedBytes")) {
        for (String phase : PHASES) {
          models.add(model(captures, config, profile, metric, phase));
        }
        models.add(model(captures, config, profile, metric, "active"));
      }
    }
    Map<String, Boolean> metricPassed = new LinkedHashMap<>();
    for (var element : models) {
      JsonObject model = element.getAsJsonObject();
      boolean withinTarget = true;
      for (var validation : model.getAsJsonArray("validation")) {
        withinTarget &=
            validation
                .getAsJsonObject()
                .getAsJsonObject("error")
                .get("withinTarget")
                .getAsBoolean();
      }
      metricPassed.merge(model.get("metric").getAsString(), withinTarget, (a, b) -> a && b);
    }
    boolean qualified = complete && config.repetitions >= 3 && readable;
    JsonObject metricStatus = new JsonObject();
    metricPassed.forEach((metric, passed) ->
        metricStatus.addProperty(metric, qualified && passed ? "validated" : "validation-failed"));
    catalogue.add("metricStatus", metricStatus);
    boolean allPassed = qualified && !models.isEmpty() && !metricPassed.containsValue(false);
    catalogue.addProperty(
        "status", !complete ? "incomplete" : allPassed ? "validated" : "validation-failed");
    catalogue.addProperty("errorTarget", FootprintModel.ERROR_TARGET);
    catalogue.addProperty("minimumRepetitions", 3);
    catalogue.add("accounting", WIRE.toJsonTree(accounting(captures)));
    write(directory.resolve("catalogue.json"), catalogue);
    System.out.println("Catalogue: " + directory.resolve("catalogue.json"));
    System.out.println("Validation: " + catalogue.get("status").getAsString());
  }

  private static JsonObject model(
      List<JsonObject> captures,
      Config config,
      WorkloadProfile profile,
      String metric,
      String phase) {
    Map<Integer, Double> fixed = new TreeMap<>();
    Map<Integer, Double> marginal = new TreeMap<>();
    Map<Integer, FootprintModel.Range> ranges = new TreeMap<>();
    Map<Integer, FootprintModel.Range> marginalRanges = new TreeMap<>();
    boolean active = phase.equals("active");
    boolean traffic = active && metric.equals("heapGraphBytes");
    String fixedPhase = active ? (config.joint() ? "idle" : "drained") : phase;
    int lower = active ? config.calibrationRequests.get(0) : 0;
    int upper = active ? config.calibrationRequests.get(1) : 0;
    int full = profile.fullSelection();
    boolean holdOutFull = !config.joint() && profile.features.size() >= 3;
    int fitRepetitions =
        !holdOutFull && config.repetitions > 1 ? config.repetitions - 1 : config.repetitions;
    Map<Integer, Double> messageMarginal = new TreeMap<>();
    Map<Integer, FootprintModel.Range> messageRanges = new TreeMap<>();
    var measuredSelections = config.selections.stream().filter(mask -> mask >= 0).sorted().toList();
    for (int selection : measuredSelections) {
      if (config.joint() && !config.fitsSelection(profile, selection)) continue;
      List<Double> values = new ArrayList<>();
      List<Double> deltas = new ArrayList<>();
      List<Double> messages = new ArrayList<>();
      for (int repetition = 0; repetition < fitRepetitions; repetition++) {
        Counts fixedLower = config.joint() ? IDLE : new Counts(lower, 0);
        double lowFixed =
            incremental(captures, selection, repetition, fixedPhase, fixedLower, metric);
        double highFixed =
            active && !config.joint()
                ? incremental(
                    captures, selection, repetition, fixedPhase, new Counts(upper, 0), metric)
                : lowFixed;
        values.add((lowFixed + highFixed) / 2);
        if (traffic) {
          // Use the slope of paired differences to remove checkpoint overhead shared by both
          // batches.
          double lowLive =
              activeDelta(captures, selection, repetition, new Counts(lower, 0), metric);
          double highLive =
              activeDelta(captures, selection, repetition, new Counts(upper, 0), metric);
          deltas.add((highLive - lowLive) / (upper - lower));
          if (config.joint()) {
            double lowMessages =
                activeDelta(captures, selection, repetition, new Counts(0, lower), metric);
            double highMessages =
                activeDelta(captures, selection, repetition, new Counts(0, upper), metric);
            messages.add((highMessages - lowMessages) / (upper - lower));
          }
        }
      }
      FootprintModel.Range range = FootprintModel.range(values);
      ranges.put(selection, range);
      fixed.put(selection, range.median());
      if (!deltas.isEmpty()) {
        FootprintModel.Range marginalRange = FootprintModel.range(deltas);
        marginalRanges.put(selection, marginalRange);
        marginal.put(selection, marginalRange.median());
      }
      if (!messages.isEmpty()) {
        var rangeMessages = FootprintModel.range(messages);
        messageRanges.put(selection, rangeMessages);
        messageMarginal.put(selection, rangeMessages.median());
      }
    }
    List<FootprintModel.Term> terms = new ArrayList<>(FootprintModel.fit(profile, fixed, "fixed"));
    if (traffic) {
      terms.addAll(FootprintModel.fit(profile, marginal, profile.basis));
    }
    if (!messageMarginal.isEmpty()) {
      terms.addAll(FootprintModel.fit(profile, messageMarginal, "liveMessages"));
    }
    JsonObject result = new JsonObject();
    result.addProperty("metric", metric);
    result.addProperty("phase", phase);
    result.addProperty("unit", "bytes");
    result.addProperty("fixedPhase", fixedPhase);
    result.add(
        "fixedCounts",
        WIRE.toJsonTree(active && !config.joint() ? config.calibrationRequests : List.of(0)));
    result.add("terms", WIRE.toJsonTree(terms));
    result.add("repeatRanges", WIRE.toJsonTree(ranges));
    result.add("marginalRepeatRanges", WIRE.toJsonTree(marginalRanges));
    if (!messageRanges.isEmpty())
      result.add("messageMarginalRepeatRanges", WIRE.toJsonTree(messageRanges));
    result.addProperty("heldOutSelection", holdOutFull ? full : -1);
    result.addProperty("fitRepetitions", fitRepetitions);
    result.add("measuredSelections", WIRE.toJsonTree(measuredSelections));
    List<Map<String, Object>> validations = new ArrayList<>();
    for (int selection : measuredSelections) {
      for (Counts counts : active ? config.activeCounts() : List.of(IDLE)) {
        boolean usedTrafficPoint =
            config.calibrationRequests.contains(counts.requests()) && counts.messages() == 0
                || config.calibrationRequests.contains(counts.messages()) && counts.requests() == 0;
        boolean heldOut =
            !config.fitsSelection(profile, selection) || (active && !usedTrafficPoint);
        if (!heldOut && fitRepetitions == config.repetitions) {
          continue;
        }
        List<Double> observations = new ArrayList<>();
        List<Double> trafficObservations = new ArrayList<>();
        for (int repetition = heldOut ? 0 : fitRepetitions;
            repetition < config.repetitions;
            repetition++) {
          observations.add(incremental(captures, selection, repetition, phase, counts, metric));
          if (config.joint() && traffic) {
            trafficObservations.add(activeDelta(captures, selection, repetition, counts, metric));
          }
        }
        FootprintModel.Range observed = FootprintModel.range(observations);
        var inputCounts =
            config.joint()
                ? Map.of(
                    "liveRequests",
                    (double) counts.requests(),
                    "liveMessages",
                    (double) counts.messages())
                : Map.of(profile.basis, (double) counts.requests());
        double prediction = FootprintModel.predict(profile, terms, selection, inputCounts);
        Map<String, Object> validation =
            new LinkedHashMap<>(
                Map.of(
                    "selection",
                    selection,
                    "concurrentRequests",
                    counts.requests(),
                    "range",
                    observed,
                    "error",
                    FootprintModel.validate(observed.median(), prediction)));
        if (config.joint()) validation.put("concurrentMessages", counts.messages());
        if (!trafficObservations.isEmpty()) {
          double predictedTraffic =
              prediction - FootprintModel.predict(profile, terms, selection, Map.of());
          var observedTraffic = FootprintModel.range(trafficObservations);
          validation.put(
              "activeTraffic",
              Map.of(
                  "observed",
                  observedTraffic,
                  "predictedBytes",
                  predictedTraffic,
                  "absoluteErrorBytes",
                  Math.abs(predictedTraffic - observedTraffic.median())));
        }
        validations.add(validation);
      }
    }
    result.add("validation", WIRE.toJsonTree(validations));
    return result;
  }

  private static double activeDelta(
      List<JsonObject> captures, int selection, int repetition, Counts counts, String metric) {
    return incremental(captures, selection, repetition, "active", counts, metric)
        - incremental(captures, selection, repetition, "drained", counts, metric);
  }

  private static List<Map<String, Object>> accounting(List<JsonObject> captures) {
    List<Map<String, Object>> results = new ArrayList<>();
    boolean baselineAvailable =
        captures.stream().anyMatch(capture -> capture.get("selection").getAsInt() == -1);
    if (!baselineAvailable) {
      return results;
    }
    for (JsonObject capture : captures) {
      int selection = capture.get("selection").getAsInt();
      int repetition = capture.get("repetition").getAsInt();
      if (selection < 0) {
        continue;
      }
      for (var value : capture.getAsJsonArray("snapshots")) {
        JsonObject snapshot = value.getAsJsonObject();
        String phase = snapshot.get("phase").getAsString();
        Counts counts = Counts.read(snapshot);
        JsonObject baseline = find(captures, -1, repetition, phase, counts);
        double processDelta =
            snapshot.get("heapUsedBytes").getAsDouble()
                - baseline.get("heapUsedBytes").getAsDouble();
        double graph =
            incremental(captures, selection, repetition, phase, counts, "heapGraphBytes");
        Map<String, Object> accounting =
            new LinkedHashMap<>(
                Map.of(
                    "selection",
                    selection,
                    "repetition",
                    repetition,
                    "phase",
                    phase,
                    "concurrentRequests",
                    counts.requests(),
                    "sampledApplicationShallowDeltaBytes",
                    sampleBytes(snapshot) - sampleBytes(baseline),
                    "postGcHeapDeltaBytes",
                    processDelta,
                    "accountedGraphBytes",
                    graph,
                    "unexplainedHeapBytes",
                    processDelta - graph));
        if (snapshot.has("concurrentMessages"))
          accounting.put("concurrentMessages", counts.messages());
        results.add(accounting);
      }
    }
    return results;
  }

  private static double incremental(
      List<JsonObject> captures,
      int selection,
      int repetition,
      String phase,
      Counts counts,
      String metric) {
    JsonObject agent = find(captures, selection, repetition, phase, counts);
    JsonObject baseline = find(captures, -1, repetition, phase, counts);
    return switch (metric) {
      case "heapGraphBytes" ->
          agent.getAsJsonObject("heapGraph").get("bytes").getAsDouble()
              + sampleBytes(agent)
              - sampleBytes(baseline);
      case "metaspaceUsedBytes" ->
          agent.getAsJsonObject("metaspace").get("usedBytes").getAsDouble()
              - baseline.getAsJsonObject("metaspace").get("usedBytes").getAsDouble();
      case "metaspaceCommittedBytes" ->
          agent.getAsJsonObject("metaspace").get("committedBytes").getAsDouble()
              - baseline.getAsJsonObject("metaspace").get("committedBytes").getAsDouble();
      default -> throw new IllegalArgumentException("Unknown metric " + metric);
    };
  }

  private static double sampleBytes(JsonObject snapshot) {
    double bytes = 0;
    for (var entry : snapshot.getAsJsonObject("applicationSamples").entrySet()) {
      bytes += entry.getValue().getAsJsonObject().get("shallowBytes").getAsDouble();
    }
    return bytes;
  }

  private static JsonObject find(
      List<JsonObject> captures, int selection, int repetition, String phase, Counts counts) {
    for (JsonObject capture : captures) {
      if (capture.get("selection").getAsInt() == selection
          && capture.get("repetition").getAsInt() == repetition) {
        for (var element : capture.getAsJsonArray("snapshots")) {
          JsonObject snapshot = element.getAsJsonObject();
          if (snapshot.get("phase").getAsString().equals(phase)
              && Counts.read(snapshot).equals(counts)) {
            return snapshot;
          }
        }
      }
    }
    throw new IllegalArgumentException(
        "Missing capture " + selection + "/" + repetition + "/" + phase + "/" + counts);
  }
}
