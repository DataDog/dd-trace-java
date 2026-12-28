package datadog.trace.agent.tooling.bytebuddy.matcher;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.util.concurrent.TimeUnit.NANOSECONDS;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Enumeration;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.infra.Blackhole;

/**
 * Cost of looking for needles in class files, over the Spring classes on the benchmark classpath.
 * Each operation is one pass over the corpus; setup prints the number of classes.
 *
 * <ul>
 *   <li>{@code sieveSmall}: {@link ConstantPoolSieve} with 13 needles (stream types and terminal
 *       names, what stream fusion looks for).
 *   <li>{@code sieveLarge}: the same with 120 needles (common method names, closer to what
 *       instrumentation matching would look for).
 *   <li>{@code sievePrefixed}: the 120 needles plus 40 prefixes (package and method-name prefixes,
 *       as {@code nameStartsWith} matchers produce).
 *   <li>{@code byteSearch}: a plain search of the whole class file for one string, {@code
 *       "java/util/stream/"}, as a baseline for what a single check costs without the sieve.
 * </ul>
 *
 * <p>Results per class: JMH's per-operation scores divided by the printed number of classes (6,412
 * with the Spring version on this classpath), 3 forks, {@code -prof gc}; none of them allocates per
 * class:
 *
 * <pre>
 *                    JDK 17      JDK 8
 *   sieveSmall       799.3 ns    741.6 ns
 *   sieveLarge      1030.9 ns    873.6 ns
 *   sievePrefixed   1558.5 ns   1466.4 ns   (5467.9 / 5335.2 ns before prefixes were bucketed)
 *   byteSearch      3032.6 ns   3299.0 ns
 * </pre>
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(NANOSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(3)
public class ConstantPoolSieveBenchmark {
  private static final String CORPUS_PREFIX = "org/springframework/";

  private static final List<String> SMALL =
      Arrays.asList(
          // owner types
          "java/util/stream/DoubleStream",
          "java/util/stream/IntStream",
          "java/util/stream/LongStream",
          "java/util/stream/Stream",
          // method names
          "allMatch",
          "anyMatch",
          "collect",
          "count",
          "findAny",
          "findFirst",
          "forEach",
          "noneMatch",
          "sum");

  private static final byte[] STREAM_PACKAGE = "java/util/stream/".getBytes(US_ASCII);

  byte[][] classes;
  ConstantPoolSieve small;
  ConstantPoolSieve large;
  ConstantPoolSieve prefixed;

  @Setup
  public void setup() throws Exception {
    List<byte[]> parsed = new ArrayList<>();
    URI jar =
        Class.forName("org.springframework.web.servlet.DispatcherServlet")
            .getProtectionDomain()
            .getCodeSource()
            .getLocation()
            .toURI();
    // a File from the URI, not URL.getPath(), which would leave a space in the path as %20
    try (JarFile jarFile = new JarFile(new File(jar))) {
      for (Enumeration<JarEntry> e = jarFile.entries(); e.hasMoreElements(); ) {
        String name = e.nextElement().getName();
        if (name.startsWith(CORPUS_PREFIX) && name.endsWith(".class")) {
          try (InputStream in = jarFile.getInputStream(jarFile.getEntry(name))) {
            parsed.add(readAll(in));
          }
        }
      }
    }
    classes = parsed.toArray(new byte[0][]);
    System.out.println("ConstantPoolSieveBenchmark corpus: " + classes.length + " classes");

    small = new ConstantPoolSieve(SMALL);
    List<String> names = new ArrayList<>(SMALL);
    for (String verb :
        new String[] {"add", "create", "get", "handle", "is", "process", "remove", "set"}) {
      for (String noun :
          new String[] {
            "Attribute",
            "Bean",
            "Context",
            "Handler",
            "Header",
            "Listener",
            "Message",
            "Name",
            "Request",
            "Response",
            "Session",
            "Type",
            "Value"
          }) {
        names.add(verb + noun);
      }
    }
    names.add("execute");
    names.add("service");
    names.add("doFilter");
    large = new ConstantPoolSieve(names);

    for (String pkg :
        new String[] {
          "com/amazonaws/",
          "com/datastax/",
          "com/mongodb/",
          "com/zaxxer/hikari/",
          "io/grpc/",
          "io/lettuce/",
          "io/netty/",
          "jakarta/servlet/",
          "javax/servlet/",
          "javax/ws/rs/",
          "okhttp3/",
          "org/apache/catalina/",
          "org/apache/http/",
          "org/apache/kafka/",
          "org/eclipse/jetty/",
          "org/hibernate/",
          "org/springframework/jdbc/",
          "org/springframework/web/",
          "redis/clients/",
          "software/amazon/awssdk/"
        }) {
      names.add(pkg + ConstantPoolSieve.PREFIX_MARKER);
    }
    for (String method :
        new String[] {
          "call",
          "dispatch",
          "doFilter",
          "doGet",
          "doPost",
          "execute",
          "handle",
          "invoke",
          "onMessage",
          "poll",
          "process",
          "query",
          "read",
          "receive",
          "run",
          "send",
          "service",
          "submit",
          "update",
          "write"
        }) {
      names.add(method + ConstantPoolSieve.PREFIX_MARKER);
    }
    prefixed = new ConstantPoolSieve(names);
  }

  @Benchmark
  public void sieveSmall(Blackhole blackhole) {
    scanAll(small, blackhole);
  }

  @Benchmark
  public void sieveLarge(Blackhole blackhole) {
    scanAll(large, blackhole);
  }

  private void scanAll(ConstantPoolSieve sieve, Blackhole blackhole) {
    BitSet present = sieve.newResult();
    for (byte[] bytes : classes) {
      present.clear();
      blackhole.consume(sieve.scan(bytes, present));
      blackhole.consume(present.cardinality());
    }
  }

  @Benchmark
  public void sievePrefixed(Blackhole blackhole) {
    scanAll(prefixed, blackhole);
  }

  @Benchmark
  public void byteSearch(Blackhole blackhole) {
    for (byte[] bytes : classes) {
      blackhole.consume(contains(bytes, STREAM_PACKAGE));
    }
  }

  private static boolean contains(byte[] haystack, byte[] needle) {
    outer:
    for (int i = 0, n = haystack.length - needle.length; i <= n; i++) {
      for (int j = 0; j < needle.length; j++) {
        if (haystack[i + j] != needle[j]) {
          continue outer;
        }
      }
      return true;
    }
    return false;
  }

  private static byte[] readAll(InputStream in) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] buffer = new byte[8192];
    for (int n; (n = in.read(buffer)) > 0; ) {
      out.write(buffer, 0, n);
    }
    return out.toByteArray();
  }
}
