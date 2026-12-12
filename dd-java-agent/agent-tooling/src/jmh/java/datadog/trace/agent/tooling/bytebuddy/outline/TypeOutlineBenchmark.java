package datadog.trace.agent.tooling.bytebuddy.outline;

import static java.util.concurrent.TimeUnit.MICROSECONDS;
import static java.util.concurrent.TimeUnit.NANOSECONDS;

import datadog.instrument.classmatch.ClassFile;
import datadog.instrument.classmatch.ClassOutline;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Enumeration;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import net.bytebuddy.description.ByteCodeElement;
import net.bytebuddy.description.field.FieldDescription;
import net.bytebuddy.description.method.MethodDescription;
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
 * <p>The arms are isolated access patterns, not a model of the agent's mix: {@code nameOnly} and
 * {@code withMembers} are the two ends of what an outline can be asked for. In PetClinic most
 * outlined types have all their members adapted.
 *
 * <ul>
 *   <li>{@code nameOnly}: name and modifiers only, as for a type rejected before its members are
 *       requested.
 *   <li>{@code withMembers}: the same, then the declared fields, methods and annotations, as when a
 *       type is memoized. Supertypes aren't resolved here: that goes through the type factory and
 *       isn't part of building the outline.
 *   <li>{@code adaptMembers} vs {@code visitMembers}: the class annotations are read, then each
 *       declared field and method the way a member matcher reads it (name and descriptor), as the
 *       memoizer does. The members come either from the adapted member lists or through {@link
 *       OutlineMembers}, which visits members that haven't been adapted with one flyweight per
 *       kind.
 * </ul>
 *
 * <p>Outlines are built mostly during agent startup, before the JIT has compiled this code, so the
 * arms also run in two other settings: {@link Cold}, one pass per fresh JVM, which takes in the
 * interpreter, C1 and the switch to compiled code the way startup does; and {@link Interpreted},
 * under {@code -Xint}, which isolates interpreted cost. This class measures steady-state compiled
 * code. {@link TypeOutlinePremainBenchmark} runs the same arms inside an agent's {@code premain};
 * on JDK 8 the JIT compiles nothing there, so it runs fully interpreted. Allocation also differs by
 * tier: C2's escape analysis can remove short-lived objects that the interpreter and C1 allocate,
 * so compare allocation within one setting.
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
 *
 * <p>Reading class annotations and then every member, adapted vs visited with flyweights (same jar,
 * Zulu 17 and 8, 3 forks, per class):
 *
 * <pre>
 *                 JDK 17               JDK 8
 *   adaptMembers  277.4 ns, 794 B      315.9 ns, 862 B
 *   visitMembers  140.1 ns, 176 B      165.7 ns, 244 B    (1.9-2.0x, -72 to -78% allocation)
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

  @Benchmark
  public void adaptMembers(Blackhole blackhole) {
    BitSet memo = new BitSet();
    for (ClassOutline outline : outlines) {
      TypeOutline type = new TypeOutline(outline);
      blackhole.consume(type.getDeclaredAnnotations());
      for (FieldDescription.InDefinedShape field : type.getDeclaredFields()) {
        touch(NO_IDS, field, memo);
      }
      for (MethodDescription.InDefinedShape method : type.getDeclaredMethods()) {
        touch(NO_IDS, method, memo);
      }
    }
    blackhole.consume(memo);
  }

  @Benchmark
  public void visitMembers(Blackhole blackhole) {
    BitSet memo = new BitSet();
    for (ClassOutline outline : outlines) {
      TypeOutline type = new TypeOutline(outline);
      blackhole.consume(type.getDeclaredAnnotations());
      OutlineMembers.visitFields(type, NO_IDS, memo, TOUCH);
      OutlineMembers.visitMethods(type, NO_IDS, memo, TOUCH);
    }
    blackhole.consume(memo);
  }

  private static final BitSet NO_IDS = new BitSet();
  private static final OutlineMembers.Visitor TOUCH = TypeOutlineBenchmark::touch;

  /** Reads a member the way a member matcher does; the bit keeps the reads from being removed. */
  private static void touch(BitSet ids, Object member, BitSet memo) {
    ByteCodeElement element = (ByteCodeElement) member;
    memo.set((element.getActualName().length() * 31 + element.getDescriptor().length()) & 1023);
  }

  private static byte[] readAll(InputStream in) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] buffer = new byte[8192];
    for (int n; (n = in.read(buffer)) > 0; ) {
      out.write(buffer, 0, n);
    }
    return out.toByteArray();
  }

  /**
   * The arms on a cold JVM: a single pass per fork, with no warmup, as at agent startup. Single
   * shots are noisy, so it takes many forks.
   */
  @BenchmarkMode(Mode.SingleShotTime)
  @OutputTimeUnit(MICROSECONDS)
  @Warmup(iterations = 0)
  @Measurement(iterations = 1)
  @Fork(25)
  public static class Cold extends TypeOutlineBenchmark {}

  /** The arms with the JIT off, isolating the interpreted cost. */
  @Fork(value = 3, jvmArgsAppend = "-Xint")
  @OutputTimeUnit(MICROSECONDS)
  @Warmup(iterations = 2, time = 2)
  @Measurement(iterations = 5, time = 2)
  public static class Interpreted extends TypeOutlineBenchmark {}
}
