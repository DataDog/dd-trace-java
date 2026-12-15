package datadog.trace.agent.tooling.bytebuddy.memoize;

import static datadog.trace.agent.tooling.bytebuddy.matcher.MemberPattern.field;
import static datadog.trace.agent.tooling.bytebuddy.matcher.MemberPattern.method;
import static datadog.trace.agent.tooling.bytebuddy.matcher.MemberPattern.methodNamed;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static net.bytebuddy.matcher.ElementMatchers.nameEndsWith;
import static net.bytebuddy.matcher.ElementMatchers.nameStartsWith;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.namedOneOf;
import static net.bytebuddy.matcher.ElementMatchers.not;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import datadog.trace.agent.tooling.bytebuddy.matcher.MemberPattern;
import datadog.trace.agent.tooling.bytebuddy.outline.OutlineBenchmarkSupport;
import datadog.trace.agent.tooling.bytebuddy.outline.OutlineMembers;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;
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
 * Cost of matching every declared member of the Spring classes on the benchmark classpath against a
 * set of member matchers shaped like the instrumentations' (names, name sets, prefixes, suffixes
 * and parameter counts; 21 for methods, 13 for fields). Members are visited through {@link
 * OutlineMembers} in both cases, so only the matching differs.
 *
 * <ul>
 *   <li>{@code everyMatcher}: each member goes through every equivalent ByteBuddy matcher chain, as
 *       the memoizer did before {@link MemberIndex}.
 *   <li>{@code indexed}: each member is routed by {@link MemberIndex} to the {@link MemberPattern}s
 *       its name could satisfy.
 * </ul>
 *
 * <p>Setup checks that both produce the same matches for every type (1,693 type and matcher matches
 * per pass). Each operation is one pass over the corpus.
 *
 * <p>Results per class (6,412 classes), same jar, 3 forks, {@code -prof gc}:
 *
 * <pre>
 *                 JDK 17               JDK 8
 *   everyMatcher  2068.9 ns, 73 B      1412.4 ns, 73 B
 *   indexed        232.3 ns, 68 B       270.5 ns, 68 B    (8.9x / 5.2x)
 * </pre>
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(NANOSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(3)
public class MemberMatchingBenchmark {
  static final List<ElementMatcher> PATTERNS = new ArrayList<>();
  static final List<ElementMatcher> CHAINS = new ArrayList<>();
  static int[] fieldIds;
  static int[] methodIds;
  static MemberIndex fieldIndex = MemberIndex.EMPTY;
  static MemberIndex methodIndex = MemberIndex.EMPTY;

  static final OutlineMembers.Visitor INDEXED_FIELD = MemberMatchingBenchmark::indexedField;
  static final OutlineMembers.Visitor INDEXED_METHOD = MemberMatchingBenchmark::indexedMethod;
  static final OutlineMembers.Visitor EVERY_FIELD = MemberMatchingBenchmark::everyField;
  static final OutlineMembers.Visitor EVERY_METHOD = MemberMatchingBenchmark::everyMethod;

  TypeDescription[] types;

  @Setup
  public void setup() throws Exception {
    PATTERNS.clear();
    CHAINS.clear();
    fieldIndex = MemberIndex.EMPTY;
    methodIndex = MemberIndex.EMPTY;
    List<Integer> fields = new ArrayList<>();
    List<Integer> methods = new ArrayList<>();

    addMethod(methods, method("subscribe"), named("subscribe"));
    addMethod(
        methods,
        methodNamed("onNext", "onError", "onComplete", "onSubscribe"),
        namedOneOf("onNext", "onError", "onComplete", "onSubscribe"));
    addMethod(methods, method("block*"), nameStartsWith("block"));
    addMethod(methods, method("*Async"), nameEndsWith("Async"));
    addMethod(methods, method("execute", "(??)?"), named("execute").and(takesArguments(2)));
    addMethod(methods, method("handle", "(?*)?"), named("handle").and(not(takesArguments(0))));
    addMethod(methods, method("service"), named("service"));
    addMethod(methods, method("doFilter", "(???)?"), named("doFilter").and(takesArguments(3)));
    addMethod(methods, method("invoke"), named("invoke"));
    addMethod(methods, method("getBean"), named("getBean"));
    addMethod(
        methods,
        method("afterPropertiesSet", "()?"),
        named("afterPropertiesSet").and(takesArguments(0)));
    addMethod(methods, method("setApplicationContext"), named("setApplicationContext"));
    addMethod(methods, method("run", "()?"), named("run").and(takesArguments(0)));
    addMethod(methods, method("call", "()?"), named("call").and(takesArguments(0)));
    addMethod(methods, method("apply", "(?)?"), named("apply").and(takesArguments(1)));
    addMethod(methods, method("accept", "(?)?"), named("accept").and(takesArguments(1)));
    addMethod(methods, method("close", "()?"), named("close").and(takesArguments(0)));
    addMethod(methods, method("start"), named("start"));
    addMethod(methods, method("stop"), named("stop"));
    addMethod(methods, method("onApplicationEvent"), named("onApplicationEvent"));
    addMethod(methods, method("process*"), nameStartsWith("process"));

    for (String name :
        new String[] {
          "logger",
          "name",
          "delegate",
          "target",
          "handler",
          "executor",
          "context",
          "next",
          "request",
          "response",
          "headers",
          "this$0",
          "value"
        }) {
      int id = add(field(name), named(name));
      fieldIndex = fieldIndex.with((MemberPattern) PATTERNS.get(id), id);
      fields.add(id);
    }
    fieldIds = fields.stream().mapToInt(Integer::intValue).toArray();
    methodIds = methods.stream().mapToInt(Integer::intValue).toArray();

    types = OutlineBenchmarkSupport.springOutlines();
    int matches = 0;
    for (TypeDescription type : types) {
      BitSet indexed = new BitSet();
      BitSet every = new BitSet();
      OutlineMembers.visitFields(type, indexed, INDEXED_FIELD);
      OutlineMembers.visitMethods(type, indexed, INDEXED_METHOD);
      OutlineMembers.visitFields(type, every, EVERY_FIELD);
      OutlineMembers.visitMethods(type, every, EVERY_METHOD);
      if (!indexed.equals(every)) {
        throw new IllegalStateException(
            "matches differ for " + type + ": " + indexed + " vs " + every);
      }
      matches += indexed.cardinality();
    }
    System.out.println("Type and matcher matches per pass: " + matches);
  }

  private static void addMethod(List<Integer> ids, MemberPattern pattern, ElementMatcher chain) {
    int id = add(pattern, chain);
    methodIndex = methodIndex.with(pattern, id);
    ids.add(id);
  }

  private static int add(MemberPattern pattern, ElementMatcher chain) {
    PATTERNS.add(pattern);
    CHAINS.add(chain);
    return PATTERNS.size() - 1;
  }

  @Benchmark
  public void everyMatcher(Blackhole blackhole) {
    BitSet memo = new BitSet();
    for (TypeDescription type : types) {
      memo.clear();
      OutlineMembers.visitFields(type, memo, EVERY_FIELD);
      OutlineMembers.visitMethods(type, memo, EVERY_METHOD);
      blackhole.consume(memo.cardinality());
    }
  }

  @Benchmark
  public void indexed(Blackhole blackhole) {
    BitSet memo = new BitSet();
    for (TypeDescription type : types) {
      memo.clear();
      OutlineMembers.visitFields(type, memo, INDEXED_FIELD);
      OutlineMembers.visitMethods(type, memo, INDEXED_METHOD);
      blackhole.consume(memo.cardinality());
    }
  }

  private static void indexedField(Object field, BitSet memo) {
    fieldIndex.match(field, memo, PATTERNS);
  }

  private static void indexedMethod(Object method, BitSet memo) {
    methodIndex.match(method, memo, PATTERNS);
  }

  private static void everyField(Object field, BitSet memo) {
    every(fieldIds, field, memo);
  }

  private static void everyMethod(Object method, BitSet memo) {
    every(methodIds, method, memo);
  }

  /** The memoizer's loop before routing: every matcher of the kind sees every member. */
  @SuppressWarnings("unchecked")
  private static void every(int[] ids, Object member, BitSet memo) {
    for (int id : ids) {
      if (!memo.get(id) && CHAINS.get(id).matches(member)) {
        memo.set(id);
      }
    }
  }
}
