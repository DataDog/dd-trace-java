package datadog.trace.agent.tooling.bytebuddy.outline;

import static java.util.concurrent.TimeUnit.NANOSECONDS;

import datadog.instrument.classmatch.ClassFile;
import datadog.instrument.classmatch.ClassOutline;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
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
 * Cost of building {@link TypeOutline}s from parsed class files, over the Spring classes on the
 * benchmark classpath (framework code of the kind the agent outlines at startup). Class files are
 * parsed once in setup, so only the outline adaptation is measured. Each operation is one pass over
 * the whole corpus; setup prints the number of classes.
 *
 * <p>The two arms are isolated access patterns, the two ends of what an outline can be asked for,
 * not a model of the agent's mix. In PetClinic most outlined types have all their members adapted.
 *
 * <ul>
 *   <li>{@code nameOnly}: name and modifiers only, as for a type rejected before its members are
 *       requested.
 *   <li>{@code withMembers}: the same, then the declared fields, methods and annotations, as when a
 *       type is memoized. Supertypes aren't resolved here: that goes through the type factory and
 *       isn't part of building the outline.
 * </ul>
 *
 * <p>Setup registers no annotations of interest, so the annotation lists are empty and {@code
 * withMembers} measures field and method adaptation only.
 *
 * <p>Results per class (6,412 classes), eager member adaptation before this change vs lazy after
 * it, 3 forks each run alternately, {@code -prof gc}:
 *
 * <pre>
 *                 JDK 17                                JDK 8
 *   nameOnly      149.7 -> 44.8 ns (3.3x), 677 -> 112 B  205.4 -> 67.3 ns (3.1x), 745 -> 180 B
 *   withMembers   152.8 -> 147.8 ns (1.03x), 714 -> 670 B 210.5 -> 199.1 ns (1.06x), 782 -> 738 B
 * </pre>
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(NANOSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(3)
public class TypeOutlineBenchmark {
  /** Spring classes in the benchmark jar (a fat jar holding the agent and its dependencies). */
  private static final String CORPUS_PREFIX = "org/springframework/";

  ClassOutline[] outlines;

  @Setup
  public void setup() throws Exception {
    List<ClassOutline> parsed = new ArrayList<>();
    String jar =
        Class.forName("org.springframework.web.servlet.DispatcherServlet")
            .getProtectionDomain()
            .getCodeSource()
            .getLocation()
            .getPath();
    try (JarFile jarFile = new JarFile(jar)) {
      for (Enumeration<JarEntry> e = jarFile.entries(); e.hasMoreElements(); ) {
        String name = e.nextElement().getName();
        if (name.startsWith(CORPUS_PREFIX) && name.endsWith(".class")) {
          try (InputStream in = jarFile.getInputStream(jarFile.getEntry(name))) {
            parsed.add(ClassFile.outline(readAll(in)));
          }
        }
      }
    }
    outlines = parsed.toArray(new ClassOutline[0]);
    System.out.println("TypeOutlineBenchmark corpus: " + outlines.length + " classes");
  }

  @Benchmark
  public void nameOnly(Blackhole blackhole) {
    for (ClassOutline outline : outlines) {
      TypeOutline type = new TypeOutline(outline);
      blackhole.consume(type.getName());
      blackhole.consume(type.getModifiers());
    }
  }

  @Benchmark
  public void withMembers(Blackhole blackhole) {
    for (ClassOutline outline : outlines) {
      TypeOutline type = new TypeOutline(outline);
      blackhole.consume(type.getName());
      blackhole.consume(type.getModifiers());
      blackhole.consume(type.getDeclaredAnnotations());
      blackhole.consume(type.getDeclaredFields());
      blackhole.consume(type.getDeclaredMethods());
    }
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
