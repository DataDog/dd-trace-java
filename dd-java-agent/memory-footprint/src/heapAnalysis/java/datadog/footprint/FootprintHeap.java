package datadog.footprint;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.graalvm.visualvm.lib.jfluid.heap.Heap;
import org.graalvm.visualvm.lib.jfluid.heap.HeapFactory;
import org.graalvm.visualvm.lib.jfluid.heap.Instance;
import org.graalvm.visualvm.lib.jfluid.heap.ObjectArrayInstance;
import org.graalvm.visualvm.lib.jfluid.heap.ObjectFieldValue;

/** Compare disjoint shallow-size cohorts in a pair of marked live heap dumps. */
public final class FootprintHeap {
  private record Cohorts(
      long dumpBytes,
      long boundedBytes,
      Map<String, Long> outside,
      Map<String, Long> owners,
      long reflectionBytes) {}

  public static void main(String[] args) throws Exception {
    if (args.length != 1)
      throw new IllegalArgumentException("Expected a matched idle capture directory");
    Path directory = Path.of(args[0]);
    var gson = new GsonBuilder().setPrettyPrinting().create();
    var run = gson.fromJson(Files.readString(directory.resolve("run.json")), JsonObject.class);
    var config = run.getAsJsonObject("config");
    int repeats = config.get("repetitions").getAsInt();
    int selection =
        config.getAsJsonArray("selections").asList().stream()
            .mapToInt(value -> value.getAsInt())
            .max()
            .orElseThrow();
    if (selection < 0
        || !config.getAsJsonArray("selections").contains(new com.google.gson.JsonPrimitive(-1))) {
      throw new IllegalArgumentException("Expected a baseline and an instrumented selection");
    }
    var pairs = new ArrayList<Map<String, Object>>();
    for (int repeat = 0; repeat < repeats; repeat++) {
      String baselinePrefix = "selection--1-run-" + repeat + "-idle";
      String agentPrefix = "selection-" + selection + "-run-" + repeat + "-idle";
      var baseline = read(directory.resolve(baselinePrefix + ".hprof"), true);
      var agent = read(directory.resolve(agentPrefix + ".hprof"), true);
      Map<String, Long> outsideDelta = subtract(agent.outside, baseline.outside);
      var changes =
          outsideDelta.entrySet().stream()
              .sorted(
                  Comparator.comparingLong(
                          (Map.Entry<String, Long> entry) -> Math.abs(entry.getValue()))
                      .reversed()
                      .thenComparing(Map.Entry::getKey))
              .limit(40)
              .map(entry -> Map.of("class", entry.getKey(), "bytes", entry.getValue()))
              .toList();
      Map<String, Object> pair =
          new TreeMap<>(
              Map.of(
                  "repetition",
                  repeat,
                  "dumpHeapDeltaBytes",
                  agent.dumpBytes - baseline.dumpBytes,
                  "boundedDeltaBytes",
                  agent.boundedBytes - baseline.boundedBytes,
                  "outsideBoundedDeltaBytes",
                  outsideDelta.values().stream().mapToLong(Long::longValue).sum(),
                  "topOutsideChanges",
                  changes,
                  "outsideOwners",
                  subtract(agent.owners, baseline.owners)));
      Path coldAgentPath = directory.resolve(agentPrefix + "-before-probe.hprof");
      if (Files.exists(coldAgentPath)) {
        var coldAgent = read(coldAgentPath, false);
        var coldBaseline = read(directory.resolve(baselinePrefix + "-before-probe.hprof"), false);
        long coldDelta = coldAgent.dumpBytes - coldBaseline.dumpBytes;
        pair.put("beforeProbeHeapDeltaBytes", coldDelta);
        pair.put("probeAddedDeltaBytes", (agent.dumpBytes - baseline.dumpBytes) - coldDelta);
        pair.put(
            "probeAddedReflectionBytes",
            (agent.reflectionBytes - baseline.reflectionBytes)
                - (coldAgent.reflectionBytes - coldBaseline.reflectionBytes));
      }
      pairs.add(pair);
    }
    String json = gson.toJson(Map.of("pairs", pairs)) + "\n";
    Files.writeString(directory.resolve("idle-ownership.json"), json);
  }

  private static Map<String, Long> subtract(Map<String, Long> left, Map<String, Long> right) {
    var delta = new TreeMap<>(left);
    right.forEach((name, size) -> delta.merge(name, -size, Long::sum));
    return delta;
  }

  private static Cohorts read(Path path, boolean marked) throws Exception {
    var heap = HeapFactory.createHeap(path.toFile());
    var probe = heap.getJavaClassByName("datadog.footprint.FootprintProbe");
    var marker = (ObjectArrayInstance) probe.getValueOfStaticField("accountedObjects");
    if (marked != (marker != null))
      throw new IllegalArgumentException("Unexpected identity marker in " + path);
    Set<Long> accounted = new HashSet<>();
    for (Instance instance : marker == null ? List.<Instance>of() : marker.getValues()) {
      if (instance == null || !accounted.add(instance.getInstanceId())) {
        throw new IllegalArgumentException("Invalid bounded identity in " + path);
      }
    }
    long bytes = 0;
    long bounded = 0;
    var outside = new HashMap<String, Long>();
    var owners = new TreeMap<String, Long>();
    Set<Long> reflection = reflectionCohort(heap);
    long reflectionBytes = 0;
    var instances = heap.getAllInstancesIterator();
    while (instances.hasNext()) {
      var instance = instances.next();
      long id = instance.getInstanceId();
      if (marker != null && id == marker.getInstanceId()) continue;
      long size = instance.getSize();
      if (reflection.contains(id)) reflectionBytes += size;
      bytes += size;
      if (accounted.remove(id)) {
        bounded += size;
      } else {
        String type = instance.getJavaClass().getName();
        outside.merge(type, size, Long::sum);
        String owner = reflection.contains(id) ? "JDK reflection" : owner(type);
        if (marked && genericOwner(owner)) owner = nearestNamedOwner(heap, instance, owner);
        owners.merge(owner, size, Long::sum);
      }
    }
    for (var type : heap.getAllClasses()) {
      var mirror = heap.getInstanceByID(type.getJavaClassId());
      if (mirror == null) continue;
      bytes += mirror.getSize();
      if (accounted.remove(mirror.getInstanceId())) {
        bounded += mirror.getSize();
      } else {
        outside.merge("java.lang.Class", mirror.getSize(), Long::sum);
        owners.merge("Class mirrors", mirror.getSize(), Long::sum);
      }
    }
    if (!accounted.isEmpty())
      throw new IllegalStateException("Missing dump identities: " + accounted.size());
    return new Cohorts(bytes, bounded, outside, owners, reflectionBytes);
  }

  private static boolean genericOwner(String owner) {
    return owner.endsWith("with unknown owner");
  }

  private static String nearestNamedOwner(Heap heap, Instance start, String fallback) {
    var visited = new HashSet<Long>();
    var frontier = List.of(start);
    // A nearby field identifies a candidate owner. The walk cannot establish a GC dominator.
    for (int depth = 0; depth < 4 && !frontier.isEmpty(); depth++) {
      var parents = new ArrayList<Instance>();
      var owners = new HashSet<String>();
      for (Instance instance : frontier) {
        for (var edge : instance.getReferences()) {
          var parent = edge.getDefiningInstance();
          if (parent == null || !visited.add(parent.getInstanceId())) continue;
          if (visited.size() > 128) return fallback;
          if (edge instanceof ObjectFieldValue field
              && field.getField().getName().equals("referent")) continue;
          var mirror = heap.getJavaClassByID(parent.getInstanceId());
          String type = mirror == null ? parent.getJavaClass().getName() : mirror.getName();
          String label = isReflection(type) ? "JDK reflection" : owner(type);
          if (genericOwner(label)) {
            parents.add(parent);
          } else if (!label.equals("Other classes")) {
            owners.add(label);
          }
        }
      }
      if (owners.size() > 1) return "Several nearby owners";
      if (!owners.isEmpty()) return owners.iterator().next();
      frontier = parents;
    }
    return fallback;
  }

  private static Set<Long> reflectionCohort(Heap heap) {
    Set<Long> seen = new HashSet<>();
    var pending = new ArrayDeque<Instance>();
    for (var type : heap.getAllClasses()) {
      if (isReflection(type.getName())) type.getInstancesIterator().forEachRemaining(pending::add);
      if (type.getName().equals("java.lang.ref.SoftReference")) {
        for (var reference : type.getInstances()) {
          if (reference.getValueOfField("referent") instanceof Instance value
              && isReflection(value.getJavaClass().getName())) pending.add(reference);
        }
      }
    }
    while (!pending.isEmpty()) {
      var instance = pending.removeFirst();
      String name = instance.getJavaClass().getName();
      if (!(isReflection(name)
              || name.endsWith("[]")
              || name.equals("java.lang.String")
              || name.equals("java.lang.ref.SoftReference"))
          || !seen.add(instance.getInstanceId())) continue;
      if (instance instanceof ObjectArrayInstance array) {
        for (var value : array.getValues()) if (value != null) pending.add(value);
      } else {
        for (var field : instance.getFieldValues()) {
          if (field instanceof ObjectFieldValue reference && reference.getInstance() != null) {
            pending.add(reference.getInstance());
          }
        }
      }
    }
    return seen;
  }

  private static boolean isReflection(String name) {
    return name.startsWith("java.lang.reflect.")
        || name.startsWith("jdk.internal.reflect.")
        || name.equals("java.lang.Class$ReflectionData")
        || name.equals("java.lang.Class$AnnotationData");
  }

  private static String owner(String name) {
    if (name.startsWith("net.bytebuddy.") || name.startsWith("datadog.trace.agent.tooling.")) {
      return "Agent instrumentation and Byte Buddy";
    }
    if (name.startsWith("datadog.") && !name.startsWith("datadog.footprint.")
        || name.startsWith("com.datadog.")) return "Other agent classes";
    if (name.startsWith("java.lang.invoke.")) return "JDK invocation classes";
    if (name.startsWith("jdk.internal.loader.")
        || name.startsWith("java.util.jar.")
        || name.startsWith("java.util.zip.")) return "JDK loader and archive classes";
    if (name.startsWith("org.apache.catalina.")
        || name.startsWith("org.apache.tomcat.")
        || name.startsWith("org.h2.")) return "Workload classes";
    if (name.startsWith("java.util.")) return "JDK collections with unknown owner";
    if (name.endsWith("[]") || name.equals("java.lang.String"))
      return "Arrays and strings with unknown owner";
    return "Other classes";
  }
}
