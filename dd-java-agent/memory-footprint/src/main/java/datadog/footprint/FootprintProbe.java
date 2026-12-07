package datadog.footprint;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.sun.management.HotSpotDiagnosticMXBean;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.lang.instrument.Instrumentation;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.sql.PreparedStatement;
import java.sql.Wrapper;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.openjdk.jol.vm.VM;

/** Development-only probe, loaded after dd-java-agent through a separate -javaagent argument. */
public final class FootprintProbe {
  private static Instrumentation instrumentation;
  private static Object[] accountedObjects;
  private static volatile Gate gate;
  private static final CountDownLatch READY = new CountDownLatch(1);
  private static int applicationPort;
  private static int messagesPort;

  private static final class Gate {
    final CountDownLatch entered;
    final CountDownLatch release = new CountDownLatch(1);
    final List<Object> samples = new CopyOnWriteArrayList<>();
    final AtomicInteger executorSpans = new AtomicInteger();

    Gate(int count) {
      entered = new CountDownLatch(count);
    }
  }

  public static void premain(String arguments, Instrumentation inst) {
    instrumentation = inst;
    String[] address = arguments.split(":", 2);
    Thread control = new Thread(() -> serve(Integer.parseInt(address[0]), address[1]));
    control.setName("footprint-probe");
    control.setDaemon(true);
    control.start();
  }

  public static void hold(Object[] samples) throws InterruptedException {
    Gate current = gate;
    if (current == null) {
      throw new IllegalStateException("No capture batch prepared");
    }
    Collections.addAll(current.samples, samples);
    current.entered.countDown();
    if (!current.release.await(180, TimeUnit.SECONDS)) {
      throw new IllegalStateException("Capture batch was not released");
    }
  }

  static void sample(Object... samples) {
    Gate current = gate;
    if (current == null) throw new IllegalStateException("No capture batch prepared");
    Collections.addAll(current.samples, samples);
  }

  static void recordExecutorSpan() {
    gate.executorSpans.incrementAndGet();
  }

  static void ready(int port, int messageDriverPort) {
    applicationPort = port;
    messagesPort = messageDriverPort;
    READY.countDown();
  }

  private static void serve(int port, String token) {
    try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port);
        BufferedReader input =
            new BufferedReader(
                new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
        PrintWriter output =
            new PrintWriter(socket.getOutputStream(), true, StandardCharsets.UTF_8)) {
      socket.setSoTimeout(240_000);
      Gson gson = new Gson();
      output.println(gson.toJson(Map.of("token", token, "pid", ProcessHandle.current().pid())));
      String line;
      while ((line = input.readLine()) != null) {
        try {
          JsonObject command = gson.fromJson(line, JsonObject.class);
          Object response = command(command);
          output.println(gson.toJson(response));
        } catch (Exception | LinkageError error) {
          error.printStackTrace(System.err);
          output.println(gson.toJson(Map.of("error", error.toString())));
        }
      }
    } catch (Exception error) {
      error.printStackTrace(System.err);
    } finally {
      release();
      // The control connection closes if the harness terminates the runner.
      System.exit(0);
    }
  }

  private static Object command(JsonObject command) throws Exception {
    return switch (command.get("op").getAsString()) {
      case "ready" -> {
        if (!READY.await(30, TimeUnit.SECONDS)) {
          throw new IllegalStateException("Workload did not start; inspect its log");
        }
        yield Map.of("applicationPort", applicationPort, "messagesPort", messagesPort);
      }
      case "initialise" -> {
        HeapGraph.initialise(instrumentation);
        ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        if (command.get("takeSnapshot").getAsBoolean()) {
          snapshot();
        }
        yield profile();
      }
      case "prepare" -> {
        int count = command.get("count").getAsInt();
        if (count < 1 || count > 128 || gate != null) {
          throw new IllegalArgumentException("Expected a fresh batch of 1..128 operations");
        }
        gate = new Gate(count);
        yield Map.of("prepared", count);
      }
      case "await" -> {
        if (gate == null || !gate.entered.await(60, TimeUnit.SECONDS)) {
          throw new IllegalStateException(
              gate.entered.getCount() + " requests did not reach the capture gate");
        }
        yield Map.of("ready", true);
      }
      case "release" -> {
        release();
        yield Map.of("released", true);
      }
      case "snapshot" -> snapshot();
      case "heapDump" -> {
        boolean mark = command.get("mark").getAsBoolean();
        if (mark) markAccountedObjects();
        try {
          var hotspot = ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class);
          hotspot.dumpHeap(command.get("path").getAsString(), true);
          yield Map.of("accountedObjects", mark ? accountedObjects.length : 0);
        } finally {
          accountedObjects = null;
        }
      }
      case "flush" -> {
        flush();
        yield Map.of("flushed", true);
      }
      case "beginExport" -> {
        Thread exporter =
            new Thread(
                () -> {
                  try {
                    flush();
                  } catch (Exception failure) {
                    failure.printStackTrace(System.err);
                  }
                },
                "footprint-export");
        exporter.setDaemon(true);
        exporter.start();
        yield Map.of("exportStarted", true);
      }
      default -> throw new IllegalArgumentException("Unknown probe command");
    };
  }

  private static void flush() throws ReflectiveOperationException {
    if (Boolean.getBoolean("footprint.agent")) {
      Class<?> agentTracer =
          Class.forName("datadog.trace.bootstrap.instrumentation.api.AgentTracer", false, null);
      Object tracer = agentTracer.getMethod("get").invoke(null);
      tracer.getClass().getMethod("flush").invoke(tracer);
    }
  }

  private static void release() {
    Gate current = gate;
    gate = null;
    if (current != null) {
      current.release.countDown();
    }
  }

  private static Map<String, Object> profile() {
    Map<String, Object> result = new LinkedHashMap<>();
    for (String key :
        List.of("java.runtime.version", "java.vm.name", "java.vm.version", "os.name", "os.arch")) {
      result.put(key, System.getProperty(key));
    }
    result.put(
        "inputArguments",
        ManagementFactory.getRuntimeMXBean().getInputArguments().stream()
            .map(argument ->
                argument.startsWith("-javaagent:") && argument.contains("probe.jar=")
                    ? argument.substring(0, argument.indexOf("probe.jar=") + "probe.jar".length())
                    : argument)
            .toList());
    result.put("jolVersion", "0.17");
    result.put("sizingMode", "jol-with-launch-instrumentation");
    result.put("jolDetails", VM.current().details());
    var hotspot = ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class);
    Map<String, String> flags = new TreeMap<>();
    for (String flag :
        List.of("UseCompressedOops", "UseCompressedClassPointers", "ObjectAlignmentInBytes")) {
      flags.put(flag, hotspot.getVMOption(flag).getValue());
    }
    result.put("layoutFlags", flags);
    Map<String, Object> effective = new TreeMap<>();
    for (Class<?> type : instrumentation.getAllLoadedClasses()) {
      List<String> methods =
          switch (type.getName()) {
            case "datadog.trace.api.InstrumenterConfig" ->
                List.of(
                    "isTraceEnabled",
                    "getIastActivation",
                    "getAppSecActivation",
                    "isFeatureFlaggingEnabled",
                    "isTelemetryEnabled",
                    "isProfilingEnabled");
            case "datadog.trace.api.Config" ->
                List.of(
                    "isRemoteConfigEnabled",
                    "isJmxFetchEnabled",
                    "isDynamicInstrumentationEnabled",
                    "isDebuggerSourceFileTrackingEnabled",
                    "getTraceFlushIntervalSeconds",
                    "isDataStreamsEnabled",
                    "isCiVisibilityEnabled",
                    "isLlmObsEnabled");
            default -> List.of();
          };
      if (!methods.isEmpty()) {
        try {
          Object config = type.getMethod("get").invoke(null);
          for (String method : methods) {
            effective.put(
                type.getSimpleName() + "." + method, type.getMethod(method).invoke(config));
          }
        } catch (ReflectiveOperationException error) {
          throw new IllegalStateException("Cannot read effective agent configuration", error);
        }
      }
    }
    result.put("effectiveConfig", effective);
    return result;
  }

  private static void markAccountedObjects() throws Exception {
    var loaded = instrumentation.getAllLoadedClasses();
    var roots = HeapGraph.staticRoots(loaded);
    var archives = HeapGraph.agentMetadataRoots(loaded, roots);
    HeapGraph.threadRoots(roots);
    HeapGraph.measure(roots, archives, objects -> accountedObjects = objects.toArray());
  }

  private static Map<String, Object> snapshot() throws Exception {
    // Enumerate roots before collection, then release every graph object before the next phase.
    Class<?>[] loaded = instrumentation.getAllLoadedClasses();
    List<HeapGraph.Root> roots = HeapGraph.staticRoots(loaded);
    var archives = HeapGraph.agentMetadataRoots(loaded, roots);
    HeapGraph.threadRoots(roots);
    Map<String, Object> applied = instrumentationState(loaded);
    Map<String, Map<String, Long>> samples = new TreeMap<>();
    long sqsRequestContexts = 0;
    long s3RequestContexts = 0;
    long jdbcRequests = 0;
    Gate current = gate;
    if (current != null) {
      var pending = new ArrayDeque<>(current.samples);
      var visited = new IdentityHashMap<Object, Boolean>();
      while (!pending.isEmpty()) {
        Object sample = pending.removeLast();
        if (visited.put(sample, Boolean.TRUE) != null) {
          continue;
        }
        if (sample instanceof FootprintMessaging.AwsRequest aws) {
          var contexts = FootprintMessaging.awsContexts(aws.attributes());
          if (!contexts.isEmpty()) {
            if (aws.sqs()) sqsRequestContexts++;
            else s3RequestContexts++;
          }
          for (Object context : contexts) {
            roots.add(new HeapGraph.Root("instrumentation", context));
          }
          sample = aws.attributes();
        }
        if (sample instanceof PreparedStatement) jdbcRequests++;
        String name = sample.getClass().getName();
        if (name.equals("org.apache.kafka.clients.producer.KafkaProducer")) {
          for (Object callback : FootprintMessaging.kafkaCallbacks(sample)) {
            roots.add(new HeapGraph.Root("instrumentation", callback));
          }
        }
        Map<String, Long> summary = samples.computeIfAbsent(name, ignored -> new TreeMap<>());
        summary.merge("count", 1L, Long::sum);
        summary.merge("shallowBytes", VM.current().sizeOf(sample), Long::sum);
        // Injected fields belong to application objects; follow only their agent-owned values.
        for (Class<?> type = sample.getClass(); type != null; type = type.getSuperclass()) {
          for (Field field : HeapGraph.declaredFields(type)) {
            if (!Modifier.isStatic(field.getModifiers()) && !field.getType().isPrimitive()) {
              Object value = HeapGraph.read(sample, field);
              if (value != null && HeapGraph.agentType(value.getClass())) {
                roots.add(new HeapGraph.Root("instrumentation", value));
              } else if (value instanceof Wrapper
                  || (value != null
                      && field.getName().equals("request")
                      && value.getClass().getName().startsWith("org.apache.catalina.connector."))) {
                pending.add(value);
              }
            }
          }
        }
      }
    }
    System.gc();
    long heapUsed = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
    HeapGraph.Result graph = HeapGraph.measure(roots, archives, null);
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("heapUsedBytes", heapUsed);
    result.put("heapGraph", graph);
    result.put("applicationSamples", samples);
    result.put("instrumentations", applied);
    result.put("loadedClasses", loaded.length);
    Map<String, Long> liveCounts = new TreeMap<>();
    liveCounts.put("sqsRequestContexts", sqsRequestContexts);
    liveCounts.put("s3RequestContexts", s3RequestContexts);
    liveCounts.put("jdbcRequests", jdbcRequests);
    liveCounts.put("executorSpans", current == null ? 0L : (long) current.executorSpans.get());
    for (String name :
        List.of("DDSpan", "PendingTrace", "ContinuableScope", "KafkaProducerCallback")) {
      liveCounts.put(
          name,
          graph.classCounts().entrySet().stream()
              .filter(entry -> entry.getKey().endsWith("." + name))
              .mapToLong(Map.Entry::getValue)
              .sum());
    }
    result.put("liveCounts", liveCounts);
    return result;
  }

  private static Map<String, Object> instrumentationState(Class<?>[] loaded) throws Exception {
    Class<?> state = null;
    Set<ClassLoader> loaders = Collections.newSetFromMap(new IdentityHashMap<>());
    loaders.add(null);
    loaders.add(FootprintProbe.class.getClassLoader());
    for (Class<?> type : loaded) {
      if (type.getName().equals("datadog.trace.agent.tooling.InstrumenterState")) {
        state = type;
      }
      if (type.getName().startsWith("org.h2.")
          || type.getName().equals("javax.servlet.http.HttpServlet")) {
        loaders.add(type.getClassLoader());
      }
    }
    List<Map<String, Object>> modules = new ArrayList<>();
    if (state != null) {
      Field namesField = state.getDeclaredField("instrumentationNames");
      Field classesField = state.getDeclaredField("instrumentationClasses");
      namesField.setAccessible(true);
      classesField.setAccessible(true);
      Object[] names = (Object[]) namesField.get(null);
      String[] classes = (String[]) classesField.get(null);
      var applicable = state.getMethod("isApplicable", ClassLoader.class, int.class);
      for (int i = 0; i < names.length; i++) {
        if (names[i] == null) {
          continue;
        }
        List<String> applied = new ArrayList<>();
        List<String> blocked = new ArrayList<>();
        for (ClassLoader loader : loaders) {
          Boolean status = (Boolean) applicable.invoke(null, loader, i);
          if (status != null) {
            (status ? applied : blocked)
                .add(loader == null ? "bootstrap" : loader.getClass().getName());
          }
        }
        modules.add(
            Map.of(
                "class",
                classes[i],
                "names",
                names[i],
                "appliedLoaders",
                applied,
                "blockedLoaders",
                blocked));
      }
    }
    return Map.of("modules", modules);
  }
}
