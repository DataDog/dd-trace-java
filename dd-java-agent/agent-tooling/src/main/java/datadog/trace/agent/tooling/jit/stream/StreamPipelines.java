package datadog.trace.agent.tooling.jit.stream;

import datadog.trace.agent.tooling.jit.stream.StreamShape.Kind;
import datadog.trace.agent.tooling.jit.stream.StreamShape.Op;
import datadog.trace.agent.tooling.jit.stream.StreamShape.Source;
import datadog.trace.agent.tooling.jit.stream.StreamShape.Terminal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.Frame;
import org.objectweb.asm.tree.analysis.SourceInterpreter;
import org.objectweb.asm.tree.analysis.SourceValue;

/**
 * Finds stream pipelines whose intermediate streams are each consumed exactly once by the next
 * call, and rewrites them in place: no code moves, so argument evaluation order and timing are
 * unchanged.
 */
final class StreamPipelines {
  private static final String FUSE = "datadog/trace/agent/tooling/jit/stream/runtime/FusedStreams";

  /**
   * SourceInterpreter that also records, for every producing instruction, the instructions
   * consuming its value.
   */
  static final class Recorder extends SourceInterpreter {
    final Map<AbstractInsnNode, Set<AbstractInsnNode>> consumers = new IdentityHashMap<>();

    Recorder() {
      super(Opcodes.ASM9);
    }

    private void use(AbstractInsnNode insn, SourceValue v) {
      for (AbstractInsnNode p : v.insns)
        consumers
            .computeIfAbsent(p, k -> Collections.newSetFromMap(new IdentityHashMap<>()))
            .add(insn);
    }

    @Override
    public SourceValue copyOperation(AbstractInsnNode insn, SourceValue v) {
      use(insn, v);
      return super.copyOperation(insn, v);
    }

    @Override
    public SourceValue unaryOperation(AbstractInsnNode insn, SourceValue v) {
      use(insn, v);
      return super.unaryOperation(insn, v);
    }

    @Override
    public SourceValue binaryOperation(AbstractInsnNode insn, SourceValue a, SourceValue b) {
      use(insn, a);
      use(insn, b);
      return super.binaryOperation(insn, a, b);
    }

    @Override
    public SourceValue ternaryOperation(
        AbstractInsnNode insn, SourceValue a, SourceValue b, SourceValue c) {
      use(insn, a);
      use(insn, b);
      use(insn, c);
      return super.ternaryOperation(insn, a, b, c);
    }

    @Override
    public SourceValue naryOperation(AbstractInsnNode insn, List<? extends SourceValue> vs) {
      for (SourceValue v : vs) use(insn, v);
      return super.naryOperation(insn, vs);
    }

    @Override
    public void returnOperation(AbstractInsnNode insn, SourceValue v, SourceValue expected) {
      use(insn, v);
      super.returnOperation(insn, v, expected);
    }
  }

  static final class Match {
    MethodInsnNode source;
    final List<MethodInsnNode> opInsns = new ArrayList<>();
    MethodInsnNode terminal;

    /** The {@code Collectors} factory call removed when fused, or null. */
    MethodInsnNode collector;

    StreamShape shape;
  }

  /** A generated site class, registered only once the whole class has been rewritten. */
  static final class PendingSite {
    final int id;
    final String binaryName;
    final byte[] bytes;

    PendingSite(int id, String binaryName, byte[] bytes) {
      this.id = id;
      this.binaryName = binaryName;
      this.bytes = bytes;
    }
  }

  /** Returns the number of pipelines rewritten in this method; their site classes go to pending. */
  static int rewrite(ClassNode cn, MethodNode mn, List<String> log, List<PendingSite> pending) {
    List<Match> matches = find(cn, mn);
    for (Match m : matches) {
      apply(cn, mn, m, pending);
      log.add(cn.name + "." + mn.name + " " + m.shape);
    }
    return matches.size();
  }

  /**
   * The pipelines in this method that would be fused, without changing it. Empty if the method
   * can't be analyzed.
   */
  static List<Match> find(ClassNode cn, MethodNode mn) {
    Recorder rec = new Recorder();
    Frame<SourceValue>[] frames;
    try {
      frames = new Analyzer<>(rec).analyze(cn.name, mn);
    } catch (AnalyzerException e) {
      return Collections.emptyList();
    }
    List<Match> matches = new ArrayList<>();
    for (AbstractInsnNode in = mn.instructions.getFirst(); in != null; in = in.getNext()) {
      if (!(in instanceof MethodInsnNode)) continue;
      Match m = match(mn, frames, rec, (MethodInsnNode) in);
      if (m != null) matches.add(m);
    }
    return matches;
  }

  /** The source line of an instruction, from the nearest preceding line number, or -1. */
  static int lineOf(AbstractInsnNode insn) {
    for (AbstractInsnNode in = insn; in != null; in = in.getPrevious()) {
      if (in instanceof LineNumberNode) {
        return ((LineNumberNode) in).line;
      }
    }
    return -1;
  }

  private static Match match(
      MethodNode mn, Frame<SourceValue>[] frames, Recorder rec, MethodInsnNode t) {
    Terminal term = null;
    for (Terminal c : Terminal.values())
      if (c.in.owner.equals(t.owner) && c.name.equals(t.name) && c.desc.equals(t.desc)) {
        term = c;
        break;
      }
    if (term == null) return null;
    Frame<SourceValue> tf = frames[mn.instructions.indexOf(t)];
    if (tf == null) return null; // unreachable
    MethodInsnNode collector = null;
    if (term
        == Terminal
            .TO_LIST) { // all three collect() terminals share a descriptor: decide by the collector
      AbstractInsnNode c = single(tf.getStack(tf.getStackSize() - 1));
      if (!(c instanceof MethodInsnNode)) return null;
      MethodInsnNode cm = (MethodInsnNode) c;
      if (!cm.owner.equals("java/util/stream/Collectors") || !soleConsumer(rec, cm, t)) {
        return null;
      }
      term = collectorTerminal(cm);
      if (term == null) return null;
      if (term.collectorDesc != null) {
        // the factory call is removed, so nothing may run between it and collect()
        if (nextReal(cm) != t) return null;
        collector = cm;
      }
    }
    Match m = new Match();
    m.collector = collector;
    m.terminal = t;
    MethodInsnNode cur = t;
    while (true) {
      Frame<SourceValue> f = frames[mn.instructions.indexOf(cur)];
      int nargs = Type.getArgumentTypes(cur.desc).length;
      AbstractInsnNode p = single(f.getStack(f.getStackSize() - 1 - nargs));
      if (!(p instanceof MethodInsnNode) || !soleConsumer(rec, p, cur)) return null;
      MethodInsnNode pm = (MethodInsnNode) p;
      if (isCollectionStream(pm) || isStringChars(pm)) {
        m.source = pm;
        break;
      }
      if (op(pm) == null) return null;
      m.opInsns.add(0, pm);
      cur = pm;
    }
    // type-check the kinds flowing through the pipeline
    Source src = isStringChars(m.source) ? Source.STRING_CHARS : Source.COLLECTION;
    if (src == Source.STRING_CHARS && term.collectorDesc != null) {
      return null; // the generated collector code only handles collection sources
    }
    Kind k = src == Source.STRING_CHARS ? Kind.INT : Kind.REF;
    List<Op> ops = new ArrayList<>();
    for (MethodInsnNode oi : m.opInsns) {
      Op op = op(oi);
      if (op.in != k) return null;
      ops.add(op);
      k = op.out;
    }
    if (term.in != k) return null;
    m.shape = new StreamShape(src, ops, term);
    return m;
  }

  /** The collect() terminal for a {@code Collectors} factory call, or null if not fused. */
  private static Terminal collectorTerminal(MethodInsnNode cm) {
    if (cm.desc.equals("()Ljava/util/stream/Collector;")) {
      switch (cm.name) {
        case "toList":
          return Terminal.TO_LIST;
        case "toSet":
          return Terminal.TO_SET;
        case "joining":
          return Terminal.JOINING;
        default:
          return null;
      }
    }
    for (Terminal t : Terminal.values()) {
      if (cm.name.equals(t.collectorName) && cm.desc.equals(t.collectorDesc)) {
        return t;
      }
    }
    return null;
  }

  /** The next instruction that executes, skipping labels, line numbers and frames. */
  private static AbstractInsnNode nextReal(AbstractInsnNode insn) {
    AbstractInsnNode next = insn.getNext();
    while (next != null && next.getOpcode() < 0) {
      next = next.getNext();
    }
    return next;
  }

  private static AbstractInsnNode single(SourceValue v) {
    return v.insns.size() == 1 ? v.insns.iterator().next() : null;
  }

  private static boolean soleConsumer(
      Recorder rec, AbstractInsnNode producer, AbstractInsnNode consumer) {
    Set<AbstractInsnNode> c = rec.consumers.get(producer);
    return c != null && c.size() == 1 && c.contains(consumer);
  }

  private static boolean isCollectionStream(MethodInsnNode m) {
    return isCollectionStream(m.getOpcode(), m.owner, m.name, m.desc);
  }

  /**
   * A {@code stream()} call on a JDK collection type. Only virtual and interface calls: {@code
   * super.stream()} inside a collection that overrides {@code stream()} would re-enter the override
   * when the source is checked. Only {@code Collection} types: other JDK types also have a {@code
   * stream()} ({@code Optional}, {@code ZipFile}, {@code ServiceLoader}, ...).
   */
  static boolean isCollectionStream(int opcode, String owner, String name, String desc) {
    return (opcode == Opcodes.INVOKEVIRTUAL || opcode == Opcodes.INVOKEINTERFACE)
        && name.equals("stream")
        && desc.equals("()Ljava/util/stream/Stream;")
        && isJdkCollection(owner);
  }

  /** Whether each {@code java/util} type seen as a {@code stream()} owner is a collection. */
  private static final Map<String, Boolean> JDK_COLLECTIONS = new ConcurrentHashMap<>();

  private static boolean isJdkCollection(String owner) {
    if (!owner.startsWith("java/util/") || owner.startsWith("java/util/stream/")) {
      return false;
    }
    Boolean known = JDK_COLLECTIONS.get(owner);
    if (known == null) {
      known = isCollection(owner);
      JDK_COLLECTIONS.put(owner, known); // racing threads compute the same answer
    }
    return known;
  }

  private static boolean isCollection(String owner) {
    try {
      // a JDK class from the bootstrap loader, not initialized
      return Collection.class.isAssignableFrom(Class.forName(owner.replace('/', '.'), false, null));
    } catch (Throwable e) {
      return false;
    }
  }

  private static boolean isStringChars(MethodInsnNode m) {
    return isStringChars(m.owner, m.name, m.desc);
  }

  static boolean isStringChars(String owner, String name, String desc) {
    return owner.equals("java/lang/String")
        && name.equals("chars")
        && desc.equals("()Ljava/util/stream/IntStream;");
  }

  private static Op op(MethodInsnNode m) {
    for (Op op : Op.values())
      if (op.name.equals(m.name) && op.desc.equals(m.desc) && op.in.owner.equals(m.owner))
        return op;
    return null;
  }

  private static void apply(ClassNode cn, MethodNode mn, Match m, List<PendingSite> pending) {
    InsnList insns = mn.instructions;
    int tmp = mn.maxLocals;
    mn.maxLocals += 1;
    // 1. source: null keeps the original instruction (identical helpful NPE); otherwise check the
    // source in place.
    InsnList s = new InsnList();
    LabelNode ok = new LabelNode();
    s.add(new InsnNode(Opcodes.DUP));
    s.add(new JumpInsnNode(Opcodes.IFNONNULL, ok));
    s.add(
        new MethodInsnNode(
            m.source.getOpcode(), m.source.owner, m.source.name, m.source.desc, m.source.itf));
    s.add(new InsnNode(Opcodes.POP));
    s.add(new InsnNode(Opcodes.ACONST_NULL));
    s.add(ok);
    if (m.shape.source == Source.COLLECTION)
      s.add(
          new MethodInsnNode(
              Opcodes.INVOKESTATIC,
              FUSE,
              "source",
              "(Ljava/lang/Object;)Ljava/lang/Object;",
              false));
    s.add(new InsnNode(Opcodes.DUP));
    s.add(new VarInsnNode(Opcodes.ASTORE, tmp));
    insns.insert(m.source, s);
    insns.remove(m.source);
    // 2. intermediate ops: hook in place, argument stays on the stack for the fused terminal.
    for (int i = 0; i < m.opInsns.size(); i++) {
      MethodInsnNode oi = m.opInsns.get(i);
      InsnList h = new InsnList();
      h.add(new InsnNode(Opcodes.DUP));
      h.add(new VarInsnNode(Opcodes.ALOAD, tmp));
      h.add(new InsnNode(Opcodes.SWAP));
      h.add(
          new MethodInsnNode(
              Opcodes.INVOKESTATIC,
              FUSE,
              m.shape.ops.get(i).name,
              "(Ljava/lang/Object;Ljava/lang/Object;)V",
              false));
      insns.insert(oi, h);
      insns.remove(oi);
    }
    // 3. a collector factory taking functions is removed: its arguments go to the fused call.
    if (m.collector != null) {
      insns.remove(m.collector);
    }
    // 4. terminal: invokedynamic linked to a class generated for this site.
    int id = StreamFusionTransformer.nextSiteId();
    String siteName = cn.name + StreamFusionTransformer.SITE_MARKER + id;
    byte[] site = StreamSiteGenerator.generate(siteName, m.shape);
    pending.add(new PendingSite(id, siteName.replace('/', '.'), site));
    Handle bsm =
        new Handle(
            Opcodes.H_INVOKESTATIC,
            FUSE,
            "bootstrap",
            "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;ILjava/lang/String;)Ljava/lang/invoke/CallSite;",
            false);
    insns.set(
        m.terminal,
        new InvokeDynamicInsnNode("fuse", m.shape.indyDesc(), bsm, id, m.shape.replayShape()));
  }
}
