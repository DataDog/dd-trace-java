package datadog.trace.agent.tooling.bytebuddy.outline;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.instrument.Instrumentation;
import java.lang.management.CompilationMXBean;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import org.openjdk.jmh.infra.Blackhole;

/**
 * Runs {@link TypeOutlineBenchmark}'s arms inside an agent's {@code premain}, where the agent
 * outlines the classes loaded before the application starts. JMH can't measure there, so this is a
 * small harness of its own: each sample is a fresh JVM whose {@code premain} loads the corpus and
 * times one pass of one arm.
 *
 * <p>Each sample reports wall time, the bytes this thread allocated during the pass, and the JIT's
 * total compilation time before and during the pass. Compilation time that stays at zero during the
 * pass means {@code premain} ran interpreted on that JVM. Allocation is checked against a known
 * allocation first, so a JVM whose allocation counter doesn't work reports that instead of a
 * number.
 *
 * <p>Run from the jmh jar, passing the JVM to measure:
 *
 * <pre>
 * java -cp agent-tooling-*-jmh.jar \
 *     datadog.trace.agent.tooling.bytebuddy.outline.TypeOutlinePremainBenchmark \
 *     -jvm /path/to/jdk/bin/java [-forks 25] [-arms nameOnly,withMembers,adaptMembers,visitMembers]
 * </pre>
 *
 * <p>Forks run round-robin across the arms, so machine drift spreads over all of them instead of
 * favoring the arms that run first.
 */
public final class TypeOutlinePremainBenchmark {
  private static final String RESULT_PREFIX = "PREMAIN_RESULT ";
  private static final List<String> ALL_ARMS =
      Arrays.asList("nameOnly", "withMembers", "adaptMembers", "visitMembers");

  private TypeOutlinePremainBenchmark() {}

  public static void main(String[] args) throws Exception {
    String jvm = null;
    int forks = 25;
    List<String> arms = ALL_ARMS;
    for (int i = 0; i < args.length; i++) {
      switch (args[i]) {
        case "-jvm":
          jvm = args[++i];
          break;
        case "-forks":
          forks = Integer.parseInt(args[++i]);
          break;
        case "-arms":
          arms = Arrays.asList(args[++i].split(","));
          break;
        default:
          throw new IllegalArgumentException("unknown option " + args[i]);
      }
    }
    if (jvm == null) {
      throw new IllegalArgumentException("-jvm <path-to-java> is required");
    }
    for (String arm : arms) {
      if (!ALL_ARMS.contains(arm)) {
        throw new IllegalArgumentException("unknown arm " + arm);
      }
    }

    String classpath =
        new File(
                TypeOutlinePremainBenchmark.class
                    .getProtectionDomain()
                    .getCodeSource()
                    .getLocation()
                    .toURI())
            .getPath();
    File agentJar = agentJar();
    System.out.println("JVM: " + jvm);
    System.out.println(firstLines(run(Arrays.asList(jvm, "-version")), 3));

    Map<String, List<Sample>> samples = new LinkedHashMap<>();
    for (String arm : arms) {
      samples.put(arm, new ArrayList<>());
    }
    for (int fork = 0; fork < forks; fork++) {
      for (String arm : arms) {
        List<String> command =
            Arrays.asList(
                jvm,
                "-cp",
                classpath,
                "-javaagent:" + agentJar.getPath() + "=" + arm,
                Target.class.getName());
        samples.get(arm).add(Sample.parse(arm, run(command)));
      }
      System.out.println("fork " + (fork + 1) + "/" + forks + " done");
    }

    System.out.println();
    System.out.println(
        "arm            median ms  [p25 .. p75] ms     median B/pass  JIT ms before  JIT ms during");
    for (Map.Entry<String, List<Sample>> entry : samples.entrySet()) {
      List<Sample> armSamples = entry.getValue();
      System.out.println(
          String.format(
              Locale.ROOT,
              "%-13s  %9.2f  [%7.2f .. %7.2f]  %14s  %13s  %13s",
              entry.getKey(),
              percentile(millis(armSamples), 50),
              percentile(millis(armSamples), 25),
              percentile(millis(armSamples), 75),
              medianBytes(armSamples),
              median(jitBefore(armSamples)),
              median(jitDuring(armSamples))));
    }
    if (samples.containsKey("adaptMembers") && samples.containsKey("visitMembers")) {
      double adapt = percentile(millis(samples.get("adaptMembers")), 50);
      double visit = percentile(millis(samples.get("visitMembers")), 50);
      System.out.println(
          String.format(
              Locale.ROOT, "%nadaptMembers / visitMembers, median time: %.3fx", adapt / visit));
    }
    System.out.println(
        "JIT ms is the JVM's total compilation time; \"n/a\" means the JVM has no JIT compiler bean.");
  }

  /** Called in each forked JVM, before {@link Target#main}. */
  public static void premain(String arm, Instrumentation instrumentation) throws Exception {
    com.sun.management.ThreadMXBean threads =
        (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    CompilationMXBean jit = ManagementFactory.getCompilationMXBean();
    boolean jitTimed = jit != null && jit.isCompilationTimeMonitoringSupported();
    long threadId = Thread.currentThread().getId();

    TypeOutlineBenchmark benchmark = new TypeOutlineBenchmark();
    benchmark.setup();
    Blackhole blackhole =
        new Blackhole(
            "Today's password is swordfish. I understand instantiating Blackholes directly is dangerous.");
    boolean allocationCounted = allocationCounted(threads, threadId, blackhole);

    long jitBefore = jitTimed ? jit.getTotalCompilationTime() : -1;
    long allocatedBefore = threads.getThreadAllocatedBytes(threadId);
    long start = System.nanoTime();
    switch (arm) {
      case "nameOnly":
        benchmark.nameOnly(blackhole);
        break;
      case "withMembers":
        benchmark.withMembers(blackhole);
        break;
      case "adaptMembers":
        benchmark.adaptMembers(blackhole);
        break;
      case "visitMembers":
        benchmark.visitMembers(blackhole);
        break;
      default:
        throw new IllegalArgumentException("unknown arm " + arm);
    }
    long nanos = System.nanoTime() - start;
    long allocated = threads.getThreadAllocatedBytes(threadId) - allocatedBefore;
    long jitDuring = jitTimed ? jit.getTotalCompilationTime() - jitBefore : -1;

    System.out.println(
        RESULT_PREFIX
            + nanos
            + " "
            + (allocationCounted ? allocated : -1)
            + " "
            + jitBefore
            + " "
            + jitDuring);
    blackhole.evaporate("Yes, I am Stephen Hawking, and know a thing or two about black holes.");
  }

  /** Whether the thread allocation counter sees a known 1 MB allocation. */
  private static boolean allocationCounted(
      com.sun.management.ThreadMXBean threads, long threadId, Blackhole blackhole) {
    if (!threads.isThreadAllocatedMemorySupported() || !threads.isThreadAllocatedMemoryEnabled()) {
      return false;
    }
    long before = threads.getThreadAllocatedBytes(threadId);
    blackhole.consume(new byte[1 << 20]);
    return threads.getThreadAllocatedBytes(threadId) - before >= 1 << 20;
  }

  /** The forked JVM's application; the measurement has already happened in {@code premain}. */
  public static final class Target {
    public static void main(String[] args) {}
  }

  private static final class Sample {
    final long nanos;
    final long bytes;
    final long jitBefore;
    final long jitDuring;

    Sample(long nanos, long bytes, long jitBefore, long jitDuring) {
      this.nanos = nanos;
      this.bytes = bytes;
      this.jitBefore = jitBefore;
      this.jitDuring = jitDuring;
    }

    static Sample parse(String arm, String output) {
      for (String line : output.split("\n")) {
        if (line.startsWith(RESULT_PREFIX)) {
          String[] fields = line.substring(RESULT_PREFIX.length()).trim().split(" ");
          return new Sample(
              Long.parseLong(fields[0]),
              Long.parseLong(fields[1]),
              Long.parseLong(fields[2]),
              Long.parseLong(fields[3]));
        }
      }
      throw new IllegalStateException("no result from " + arm + " fork:\n" + output);
    }
  }

  private static File agentJar() throws IOException {
    File jar = File.createTempFile("type-outline-premain", ".jar");
    jar.deleteOnExit();
    Manifest manifest = new Manifest();
    manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
    // the agent class itself is found on the forked JVM's classpath, the jmh jar
    manifest
        .getMainAttributes()
        .put(new Attributes.Name("Premain-Class"), TypeOutlinePremainBenchmark.class.getName());
    try (JarOutputStream out = new JarOutputStream(new FileOutputStream(jar), manifest)) {
      // a manifest is all the agent jar needs
    }
    return jar;
  }

  private static String run(List<String> command) throws IOException, InterruptedException {
    Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
    StringBuilder output = new StringBuilder();
    try (BufferedReader reader =
        new BufferedReader(
            new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
      for (String line; (line = reader.readLine()) != null; ) {
        output.append(line).append('\n');
      }
    }
    int exit = process.waitFor();
    if (exit != 0) {
      throw new IllegalStateException("exit " + exit + " from " + command + ":\n" + output);
    }
    return output.toString();
  }

  private static String firstLines(String text, int count) {
    String[] lines = text.split("\n");
    return String.join("\n", Arrays.asList(lines).subList(0, Math.min(count, lines.length)));
  }

  private static List<Double> millis(List<Sample> samples) {
    List<Double> values = new ArrayList<>();
    for (Sample sample : samples) {
      values.add(sample.nanos / 1e6);
    }
    return values;
  }

  private static String medianBytes(List<Sample> samples) {
    List<Long> values = new ArrayList<>();
    for (Sample sample : samples) {
      if (sample.bytes < 0) {
        return "not counted";
      }
      values.add(sample.bytes);
    }
    return median(values);
  }

  private static List<Long> jitBefore(List<Sample> samples) {
    List<Long> values = new ArrayList<>();
    for (Sample sample : samples) {
      values.add(sample.jitBefore);
    }
    return values;
  }

  private static List<Long> jitDuring(List<Sample> samples) {
    List<Long> values = new ArrayList<>();
    for (Sample sample : samples) {
      values.add(sample.jitDuring);
    }
    return values;
  }

  private static String median(List<Long> values) {
    List<Long> sorted = new ArrayList<>(values);
    Collections.sort(sorted);
    long median = sorted.get(sorted.size() / 2);
    return median < 0 ? "n/a" : Long.toString(median);
  }

  private static double percentile(List<Double> values, int percent) {
    List<Double> sorted = new ArrayList<>(values);
    Collections.sort(sorted);
    int index = (int) Math.round((sorted.size() - 1) * percent / 100.0);
    return sorted.get(index);
  }
}
