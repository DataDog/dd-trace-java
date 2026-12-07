package datadog.trace.agent.tooling.jit.stream;

import java.util.List;
import org.objectweb.asm.Type;

/**
 * A matched pipeline: source, intermediate ops and terminal, with element kinds flowing through.
 */
final class StreamShape {
  enum Kind {
    REF("java/util/stream/Stream"),
    INT("java/util/stream/IntStream"),
    LONG("java/util/stream/LongStream");
    final String owner;

    Kind(String owner) {
      this.owner = owner;
    }
  }

  enum Source {
    COLLECTION,
    STRING_CHARS
  }

  enum Op {
    FILTER(
        Kind.REF,
        "filter",
        "(Ljava/util/function/Predicate;)Ljava/util/stream/Stream;",
        Kind.REF,
        "java/util/function/Predicate",
        "test",
        "(Ljava/lang/Object;)Z"),
    MAP(
        Kind.REF,
        "map",
        "(Ljava/util/function/Function;)Ljava/util/stream/Stream;",
        Kind.REF,
        "java/util/function/Function",
        "apply",
        "(Ljava/lang/Object;)Ljava/lang/Object;"),
    MAP_TO_INT(
        Kind.REF,
        "mapToInt",
        "(Ljava/util/function/ToIntFunction;)Ljava/util/stream/IntStream;",
        Kind.INT,
        "java/util/function/ToIntFunction",
        "applyAsInt",
        "(Ljava/lang/Object;)I"),
    MAP_TO_LONG(
        Kind.REF,
        "mapToLong",
        "(Ljava/util/function/ToLongFunction;)Ljava/util/stream/LongStream;",
        Kind.LONG,
        "java/util/function/ToLongFunction",
        "applyAsLong",
        "(Ljava/lang/Object;)J"),
    MAP_TO_OBJ(
        Kind.INT,
        "mapToObj",
        "(Ljava/util/function/IntFunction;)Ljava/util/stream/Stream;",
        Kind.REF,
        "java/util/function/IntFunction",
        "apply",
        "(I)Ljava/lang/Object;");
    final Kind in, out;
    final String name, desc, fnOwner, fnName, fnDesc;

    Op(Kind in, String name, String desc, Kind out, String fnOwner, String fnName, String fnDesc) {
      this.in = in;
      this.name = name;
      this.desc = desc;
      this.out = out;
      this.fnOwner = fnOwner;
      this.fnName = fnName;
      this.fnDesc = fnDesc;
    }

    String argDesc() {
      return "L" + fnOwner + ";";
    }
  }

  enum Terminal {
    TO_LIST(Kind.REF, "collect", "(Ljava/util/stream/Collector;)Ljava/lang/Object;", false),
    TO_SET(Kind.REF, "collect", "(Ljava/util/stream/Collector;)Ljava/lang/Object;", false),
    JOINING(Kind.REF, "collect", "(Ljava/util/stream/Collector;)Ljava/lang/Object;", false),
    GROUPING_BY(
        Kind.REF,
        "collect",
        "(Ljava/util/stream/Collector;)Ljava/lang/Object;",
        "groupingBy",
        "(Ljava/util/function/Function;)Ljava/util/stream/Collector;"),
    TO_MAP(
        Kind.REF,
        "collect",
        "(Ljava/util/stream/Collector;)Ljava/lang/Object;",
        "toMap",
        "(Ljava/util/function/Function;Ljava/util/function/Function;)Ljava/util/stream/Collector;"),
    ANY_MATCH(Kind.REF, "anyMatch", "(Ljava/util/function/Predicate;)Z", true),
    ALL_MATCH(Kind.REF, "allMatch", "(Ljava/util/function/Predicate;)Z", true),
    NONE_MATCH(Kind.REF, "noneMatch", "(Ljava/util/function/Predicate;)Z", true),
    FIND_FIRST(Kind.REF, "findFirst", "()Ljava/util/Optional;", true),
    FIND_ANY(Kind.REF, "findAny", "()Ljava/util/Optional;", true),
    FOR_EACH(Kind.REF, "forEach", "(Ljava/util/function/Consumer;)V", false),
    SUM_INT(Kind.INT, "sum", "()I", false),
    SUM_LONG(Kind.LONG, "sum", "()J", false);

    final Kind in;
    final String name, desc;
    final boolean shortCircuit;

    /**
     * For a collector whose factory takes functions: the {@code Collectors} factory's name and
     * descriptor. The factory call is removed when fused, so the fused call takes the factory's
     * arguments instead of the collector. Null for every other terminal.
     */
    final String collectorName, collectorDesc;

    Terminal(Kind in, String name, String desc, boolean shortCircuit) {
      this(in, name, desc, shortCircuit, null, null);
    }

    Terminal(Kind in, String name, String desc, String collectorName, String collectorDesc) {
      this(in, name, desc, false, collectorName, collectorDesc);
    }

    Terminal(
        Kind in,
        String name,
        String desc,
        boolean shortCircuit,
        String collectorName,
        String collectorDesc) {
      this.in = in;
      this.name = name;
      this.desc = desc;
      this.shortCircuit = shortCircuit;
      this.collectorName = collectorName;
      this.collectorDesc = collectorDesc;
    }

    /** Descriptor of the terminal's argument, or null when it takes none. */
    String argDesc() {
      return desc.startsWith("()") ? null : desc.substring(1, desc.indexOf(')'));
    }

    /** Descriptors of the fused call's terminal arguments: the factory's, or the terminal's own. */
    String fusedArgDescs() {
      String d = collectorDesc != null ? collectorDesc : desc;
      return d.substring(1, d.indexOf(')'));
    }

    /** Number of terminal argument slots in the fused call (all references). */
    int fusedArgCount() {
      return Type.getArgumentTypes("(" + fusedArgDescs() + ")V").length;
    }
  }

  final Source source;
  final List<Op> ops;
  final Terminal terminal;

  StreamShape(Source source, List<Op> ops, Terminal terminal) {
    this.source = source;
    this.ops = ops;
    this.terminal = terminal;
  }

  /**
   * Descriptor of the fused invokedynamic: (source, op args..., terminal arg?) -> terminal result.
   */
  String indyDesc() {
    StringBuilder sb = new StringBuilder("(Ljava/lang/Object;");
    for (Op op : ops) sb.append(op.argDesc());
    String td = terminal.desc;
    sb.append(terminal.fusedArgDescs()).append(td.substring(td.indexOf(')')));
    return sb.toString();
  }

  /**
   * The bootstrap argument a site is replayed from when its generated class can't be linked: {@code
   * <C|S>|op,op,...|TERMINAL}, read by {@code FusedStreams.Replay}.
   */
  String replayShape() {
    StringBuilder sb = new StringBuilder(source == Source.COLLECTION ? "C|" : "S|");
    for (int i = 0; i < ops.size(); i++) {
      if (i > 0) {
        sb.append(',');
      }
      sb.append(ops.get(i).name);
    }
    return sb.append('|').append(terminal.name()).toString();
  }

  @Override
  public String toString() {
    StringBuilder sb = new StringBuilder(source == Source.COLLECTION ? "stream" : "chars");
    for (Op op : ops) sb.append('>').append(op.name);
    return sb.append('>').append(terminal.name()).toString();
  }
}
