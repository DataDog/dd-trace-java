package datadog.trace.agent.tooling.jit.stream;

import static org.objectweb.asm.Opcodes.AASTORE;
import static org.objectweb.asm.Opcodes.ACC_FINAL;
import static org.objectweb.asm.Opcodes.ACC_PUBLIC;
import static org.objectweb.asm.Opcodes.ACC_STATIC;
import static org.objectweb.asm.Opcodes.ACC_SUPER;
import static org.objectweb.asm.Opcodes.ALOAD;
import static org.objectweb.asm.Opcodes.ANEWARRAY;
import static org.objectweb.asm.Opcodes.ARETURN;
import static org.objectweb.asm.Opcodes.ASTORE;
import static org.objectweb.asm.Opcodes.ATHROW;
import static org.objectweb.asm.Opcodes.CHECKCAST;
import static org.objectweb.asm.Opcodes.DSTORE;
import static org.objectweb.asm.Opcodes.DUP;
import static org.objectweb.asm.Opcodes.GETFIELD;
import static org.objectweb.asm.Opcodes.GOTO;
import static org.objectweb.asm.Opcodes.IADD;
import static org.objectweb.asm.Opcodes.ICONST_0;
import static org.objectweb.asm.Opcodes.ICONST_1;
import static org.objectweb.asm.Opcodes.ICONST_2;
import static org.objectweb.asm.Opcodes.ICONST_3;
import static org.objectweb.asm.Opcodes.IFEQ;
import static org.objectweb.asm.Opcodes.IFNE;
import static org.objectweb.asm.Opcodes.IFNULL;
import static org.objectweb.asm.Opcodes.IF_ICMPGE;
import static org.objectweb.asm.Opcodes.ILOAD;
import static org.objectweb.asm.Opcodes.INSTANCEOF;
import static org.objectweb.asm.Opcodes.INVOKEINTERFACE;
import static org.objectweb.asm.Opcodes.INVOKESPECIAL;
import static org.objectweb.asm.Opcodes.INVOKESTATIC;
import static org.objectweb.asm.Opcodes.INVOKEVIRTUAL;
import static org.objectweb.asm.Opcodes.IRETURN;
import static org.objectweb.asm.Opcodes.ISTORE;
import static org.objectweb.asm.Opcodes.IXOR;
import static org.objectweb.asm.Opcodes.LADD;
import static org.objectweb.asm.Opcodes.LLOAD;
import static org.objectweb.asm.Opcodes.LRETURN;
import static org.objectweb.asm.Opcodes.LSTORE;
import static org.objectweb.asm.Opcodes.NEW;
import static org.objectweb.asm.Opcodes.POP;
import static org.objectweb.asm.Opcodes.POP2;
import static org.objectweb.asm.Opcodes.PUTFIELD;
import static org.objectweb.asm.Opcodes.RETURN;
import static org.objectweb.asm.Opcodes.V1_8;

import datadog.trace.agent.tooling.jit.stream.StreamShape.Kind;
import datadog.trace.agent.tooling.jit.stream.StreamShape.Op;
import datadog.trace.agent.tooling.jit.stream.StreamShape.Source;
import datadog.trace.agent.tooling.jit.stream.StreamShape.Terminal;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Type;

/**
 * Generates the per-site hidden class: a sink holding the pipeline's functions and terminal state,
 * and a static {@code fuse} method that traverses the source with its own spliterator (or a charAt
 * loop for String.chars()).
 */
final class StreamSiteGenerator {
  private static final String FUSE = "datadog/trace/bootstrap/jit/StreamFusion";
  private static final String FALLBACK = "datadog/trace/bootstrap/jit/StreamFusion$Fallback";
  private static final String FUNCTION = "Ljava/util/function/Function;";

  /**
   * JDK 8's {@code toMap} merges with a throwing merger; 9+ uses {@code putIfAbsent} and a
   * different duplicate-key message. Site classes are generated for the running JDK.
   */
  private static final boolean JDK8 =
      System.getProperty("java.specification.version", "").startsWith("1.");

  static byte[] generate(String name, StreamShape shape) {
    ClassWriter cw =
        new ClassWriter(ClassWriter.COMPUTE_FRAMES) {
          @Override
          protected String getCommonSuperClass(String a, String b) {
            return "java/lang/Object";
          }
        };
    boolean coll = shape.source == Source.COLLECTION;
    Terminal t = shape.terminal;
    cw.visit(V1_8, ACC_FINAL | ACC_SUPER, name, null, "java/lang/Object", interfaces(shape));
    for (int i = 0; i < shape.ops.size(); i++)
      cw.visitField(0, "f" + i, shape.ops.get(i).argDesc(), null, null).visitEnd();
    for (String[] field : termFields(t)) {
      cw.visitField(0, field[0], field[1], null, null).visitEnd();
    }
    switch (t) {
      case TO_LIST:
        cw.visitField(0, "out", "Ljava/util/List;", null, null).visitEnd();
        break;
      case TO_SET:
        cw.visitField(0, "out", "Ljava/util/Set;", null, null).visitEnd();
        break;
      case JOINING:
        cw.visitField(0, "out", "Ljava/lang/StringBuilder;", null, null).visitEnd();
        break;
      case GROUPING_BY:
      case TO_MAP:
        cw.visitField(0, "out", "Ljava/util/Map;", null, null).visitEnd();
        break;
      case ANY_MATCH:
      case ALL_MATCH:
      case NONE_MATCH:
        cw.visitField(0, "stop", "Z", null, null).visitEnd();
        break;
      case FIND_FIRST:
      case FIND_ANY:
        cw.visitField(0, "hasValue", "Z", null, null).visitEnd();
        cw.visitField(0, "value", "Ljava/lang/Object;", null, null).visitEnd();
        break;
      case SUM_INT:
        cw.visitField(0, "acc", "I", null, null).visitEnd();
        break;
      case SUM_LONG:
        cw.visitField(0, "acc", "J", null, null).visitEnd();
        break;
      default:
        break;
    }
    MethodVisitor init = cw.visitMethod(0, "<init>", "()V", null, null);
    init.visitCode();
    init.visitVarInsn(ALOAD, 0);
    init.visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
    init.visitInsn(RETURN);
    init.visitMaxs(0, 0);
    init.visitEnd();
    genStep(cw, name, shape);
    genFuse(cw, name, shape);
    if (t == Terminal.GROUPING_BY) {
      genNewList(cw);
    } else if (t == Terminal.TO_MAP && JDK8) {
      genThrowingMerger(cw);
    }
    cw.visitEnd();
    return cw.toByteArray();
  }

  /** Fields holding the terminal's arguments, as {name, descriptor} pairs. */
  private static String[][] termFields(Terminal t) {
    switch (t) {
      case TO_LIST:
      case TO_SET:
      case JOINING:
        return new String[0][]; // the collector isn't used when fused
      case GROUPING_BY:
        return new String[][] {{"t", FUNCTION}};
      case TO_MAP:
        return new String[][] {{"t", FUNCTION}, {"t2", FUNCTION}};
      default:
        String arg = t.argDesc();
        return arg == null ? new String[0][] : new String[][] {{"t", arg}};
    }
  }

  /**
   * The site class is the sink ({@code Consumer}); for {@code groupingBy} it is also the {@code
   * computeIfAbsent} function creating each group's list, and for JDK 8 {@code toMap} the throwing
   * merger.
   */
  private static String[] interfaces(StreamShape shape) {
    if (shape.source != Source.COLLECTION) {
      return null;
    }
    switch (shape.terminal) {
      case GROUPING_BY:
        return new String[] {"java/util/function/Consumer", "java/util/function/Function"};
      case TO_MAP:
        return JDK8
            ? new String[] {"java/util/function/Consumer", "java/util/function/BiFunction"}
            : new String[] {"java/util/function/Consumer"};
      default:
        return new String[] {"java/util/function/Consumer"};
    }
  }

  /** {@code k -> downstreamSupplier.get()} for {@code groupingBy}'s {@code toList()}. */
  private static void genNewList(ClassWriter cw) {
    MethodVisitor mv =
        cw.visitMethod(ACC_PUBLIC, "apply", "(Ljava/lang/Object;)Ljava/lang/Object;", null, null);
    mv.visitCode();
    mv.visitTypeInsn(NEW, "java/util/ArrayList");
    mv.visitInsn(DUP);
    mv.visitMethodInsn(INVOKESPECIAL, "java/util/ArrayList", "<init>", "()V", false);
    mv.visitInsn(ARETURN);
    mv.visitMaxs(0, 0);
    mv.visitEnd();
  }

  /** JDK 8 {@code Collectors.throwingMerger()}: the message names the existing value. */
  private static void genThrowingMerger(ClassWriter cw) {
    MethodVisitor mv =
        cw.visitMethod(
            ACC_PUBLIC,
            "apply",
            "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;",
            null,
            null);
    mv.visitCode();
    mv.visitTypeInsn(NEW, "java/lang/IllegalStateException");
    mv.visitInsn(DUP);
    mv.visitLdcInsn("Duplicate key %s");
    mv.visitInsn(ICONST_1);
    mv.visitTypeInsn(ANEWARRAY, "java/lang/Object");
    mv.visitInsn(DUP);
    mv.visitInsn(ICONST_0);
    mv.visitVarInsn(ALOAD, 1);
    mv.visitInsn(AASTORE);
    mv.visitMethodInsn(
        INVOKESTATIC,
        "java/lang/String",
        "format",
        "(Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/String;",
        false);
    mv.visitMethodInsn(
        INVOKESPECIAL, "java/lang/IllegalStateException", "<init>", "(Ljava/lang/String;)V", false);
    mv.visitInsn(ATHROW);
    mv.visitMaxs(0, 0);
    mv.visitEnd();
  }

  private static String flag(Terminal t) {
    return (t == Terminal.FIND_FIRST || t == Terminal.FIND_ANY) ? "hasValue" : "stop";
  }

  private static void genStep(ClassWriter cw, String name, StreamShape shape) {
    boolean coll = shape.source == Source.COLLECTION;
    MethodVisitor mv =
        cw.visitMethod(
            coll ? ACC_PUBLIC : 0,
            coll ? "accept" : "step",
            coll ? "(Ljava/lang/Object;)V" : "(I)V",
            null,
            null);
    mv.visitCode();
    int v = 1, next = 2;
    Kind k = coll ? Kind.REF : Kind.INT;
    for (int i = 0; i < shape.ops.size(); i++) {
      Op op = shape.ops.get(i);
      mv.visitVarInsn(ALOAD, 0);
      mv.visitFieldInsn(GETFIELD, name, "f" + i, op.argDesc());
      mv.visitVarInsn(k == Kind.INT ? ILOAD : ALOAD, v);
      mv.visitMethodInsn(INVOKEINTERFACE, op.fnOwner, op.fnName, op.fnDesc, true);
      switch (op) {
        case FILTER:
          {
            Label pass = new Label();
            mv.visitJumpInsn(IFNE, pass);
            mv.visitInsn(RETURN);
            mv.visitLabel(pass);
            break;
          }
        case MAP:
          mv.visitVarInsn(ASTORE, v);
          break;
        case MAP_TO_INT:
          mv.visitVarInsn(ISTORE, next);
          v = next;
          next += 1;
          break;
        case MAP_TO_LONG:
          mv.visitVarInsn(LSTORE, next);
          v = next;
          next += 2;
          break;
        case MAP_TO_DOUBLE:
          mv.visitVarInsn(DSTORE, next);
          v = next;
          next += 2;
          break;
        case MAP_TO_OBJ:
          mv.visitVarInsn(ASTORE, next);
          v = next;
          next += 1;
          break;
      }
      k = op.out;
    }
    Terminal t = shape.terminal;
    Label ret = new Label();
    switch (t) {
      case TO_LIST:
      case TO_SET:
        {
          String owner = t == Terminal.TO_LIST ? "java/util/List" : "java/util/Set";
          mv.visitVarInsn(ALOAD, 0);
          mv.visitFieldInsn(GETFIELD, name, "out", "L" + owner + ";");
          mv.visitVarInsn(ALOAD, v);
          mv.visitMethodInsn(INVOKEINTERFACE, owner, "add", "(Ljava/lang/Object;)Z", true);
          mv.visitInsn(POP);
          break;
        }
      case JOINING:
        mv.visitVarInsn(ALOAD, 0);
        mv.visitFieldInsn(GETFIELD, name, "out", "Ljava/lang/StringBuilder;");
        mv.visitVarInsn(ALOAD, v);
        mv.visitTypeInsn(CHECKCAST, "java/lang/CharSequence");
        mv.visitMethodInsn(
            INVOKEVIRTUAL,
            "java/lang/StringBuilder",
            "append",
            "(Ljava/lang/CharSequence;)Ljava/lang/StringBuilder;",
            false);
        mv.visitInsn(POP);
        break;
      case GROUPING_BY:
        {
          // Collectors.groupingBy accumulator (JDK 8-25):
          // key = requireNonNull(classifier.apply(t), msg); m.computeIfAbsent(key, ..).add(t)
          int key = next;
          mv.visitVarInsn(ALOAD, 0);
          mv.visitFieldInsn(GETFIELD, name, "t", FUNCTION);
          mv.visitVarInsn(ALOAD, v);
          mv.visitMethodInsn(
              INVOKEINTERFACE,
              "java/util/function/Function",
              "apply",
              "(Ljava/lang/Object;)Ljava/lang/Object;",
              true);
          mv.visitLdcInsn("element cannot be mapped to a null key");
          mv.visitMethodInsn(
              INVOKESTATIC,
              "java/util/Objects",
              "requireNonNull",
              "(Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/Object;",
              false);
          mv.visitVarInsn(ASTORE, key);
          mv.visitVarInsn(ALOAD, 0);
          mv.visitFieldInsn(GETFIELD, name, "out", "Ljava/util/Map;");
          mv.visitVarInsn(ALOAD, key);
          mv.visitVarInsn(ALOAD, 0);
          mv.visitMethodInsn(
              INVOKEINTERFACE,
              "java/util/Map",
              "computeIfAbsent",
              "(Ljava/lang/Object;Ljava/util/function/Function;)Ljava/lang/Object;",
              true);
          mv.visitTypeInsn(CHECKCAST, "java/util/List");
          mv.visitVarInsn(ALOAD, v);
          mv.visitMethodInsn(
              INVOKEINTERFACE, "java/util/List", "add", "(Ljava/lang/Object;)Z", true);
          mv.visitInsn(POP);
          break;
        }
      case TO_MAP:
        if (JDK8) {
          // JDK 8: map.merge(keyMapper.apply(t), valueMapper.apply(t), throwingMerger())
          mv.visitVarInsn(ALOAD, 0);
          mv.visitFieldInsn(GETFIELD, name, "out", "Ljava/util/Map;");
          applyFunction(mv, name, "t", v);
          applyFunction(mv, name, "t2", v);
          mv.visitVarInsn(ALOAD, 0);
          mv.visitMethodInsn(
              INVOKEINTERFACE,
              "java/util/Map",
              "merge",
              "(Ljava/lang/Object;Ljava/lang/Object;Ljava/util/function/BiFunction;)Ljava/lang/Object;",
              true);
          mv.visitInsn(POP);
        } else {
          // 9+ uniqKeysMapAccumulator: k = keyMapper.apply(t); v = requireNonNull(valueMapper
          // .apply(t)); u = map.putIfAbsent(k, v); if (u != null) throw duplicateKeyException
          int key = next, value = next + 1, old = next + 2;
          applyFunction(mv, name, "t", v);
          mv.visitVarInsn(ASTORE, key);
          applyFunction(mv, name, "t2", v);
          mv.visitMethodInsn(
              INVOKESTATIC,
              "java/util/Objects",
              "requireNonNull",
              "(Ljava/lang/Object;)Ljava/lang/Object;",
              false);
          mv.visitVarInsn(ASTORE, value);
          mv.visitVarInsn(ALOAD, 0);
          mv.visitFieldInsn(GETFIELD, name, "out", "Ljava/util/Map;");
          mv.visitVarInsn(ALOAD, key);
          mv.visitVarInsn(ALOAD, value);
          mv.visitMethodInsn(
              INVOKEINTERFACE,
              "java/util/Map",
              "putIfAbsent",
              "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;",
              true);
          mv.visitVarInsn(ASTORE, old);
          mv.visitVarInsn(ALOAD, old);
          mv.visitJumpInsn(IFNULL, ret);
          mv.visitTypeInsn(NEW, "java/lang/IllegalStateException");
          mv.visitInsn(DUP);
          mv.visitLdcInsn("Duplicate key %s (attempted merging values %s and %s)");
          mv.visitInsn(ICONST_3);
          mv.visitTypeInsn(ANEWARRAY, "java/lang/Object");
          int[] slots = {key, old, value};
          int[] idx = {ICONST_0, ICONST_1, ICONST_2};
          for (int i = 0; i < 3; i++) {
            mv.visitInsn(DUP);
            mv.visitInsn(idx[i]);
            mv.visitVarInsn(ALOAD, slots[i]);
            mv.visitInsn(AASTORE);
          }
          mv.visitMethodInsn(
              INVOKESTATIC,
              "java/lang/String",
              "format",
              "(Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/String;",
              false);
          mv.visitMethodInsn(
              INVOKESPECIAL,
              "java/lang/IllegalStateException",
              "<init>",
              "(Ljava/lang/String;)V",
              false);
          mv.visitInsn(ATHROW);
        }
        break;
      case ANY_MATCH:
      case ALL_MATCH:
      case NONE_MATCH:
        // MatchOps.MatchSink: if (!stop && predicate.test(t) == stopOnPredicateMatches) stop = true
        mv.visitVarInsn(ALOAD, 0);
        mv.visitFieldInsn(GETFIELD, name, "stop", "Z");
        mv.visitJumpInsn(IFNE, ret);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitFieldInsn(GETFIELD, name, "t", "Ljava/util/function/Predicate;");
        mv.visitVarInsn(ALOAD, v);
        mv.visitMethodInsn(
            INVOKEINTERFACE, "java/util/function/Predicate", "test", "(Ljava/lang/Object;)Z", true);
        mv.visitJumpInsn(t == Terminal.ALL_MATCH ? IFNE : IFEQ, ret);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitInsn(ICONST_1);
        mv.visitFieldInsn(PUTFIELD, name, "stop", "Z");
        break;
      case FIND_FIRST:
      case FIND_ANY:
        // FindOps.FindSink: if (!hasValue) { hasValue = true; value = t; }
        mv.visitVarInsn(ALOAD, 0);
        mv.visitFieldInsn(GETFIELD, name, "hasValue", "Z");
        mv.visitJumpInsn(IFNE, ret);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitInsn(ICONST_1);
        mv.visitFieldInsn(PUTFIELD, name, "hasValue", "Z");
        mv.visitVarInsn(ALOAD, 0);
        mv.visitVarInsn(ALOAD, v);
        mv.visitFieldInsn(PUTFIELD, name, "value", "Ljava/lang/Object;");
        break;
      case FOR_EACH:
        mv.visitVarInsn(ALOAD, 0);
        mv.visitFieldInsn(GETFIELD, name, "t", "Ljava/util/function/Consumer;");
        mv.visitVarInsn(ALOAD, v);
        mv.visitMethodInsn(
            INVOKEINTERFACE,
            "java/util/function/Consumer",
            "accept",
            "(Ljava/lang/Object;)V",
            true);
        break;
      case SUM_INT:
        mv.visitVarInsn(ALOAD, 0);
        mv.visitInsn(DUP);
        mv.visitFieldInsn(GETFIELD, name, "acc", "I");
        mv.visitVarInsn(ILOAD, v);
        mv.visitInsn(IADD);
        mv.visitFieldInsn(PUTFIELD, name, "acc", "I");
        break;
      case SUM_LONG:
        mv.visitVarInsn(ALOAD, 0);
        mv.visitInsn(DUP);
        mv.visitFieldInsn(GETFIELD, name, "acc", "J");
        mv.visitVarInsn(LLOAD, v);
        mv.visitInsn(LADD);
        mv.visitFieldInsn(PUTFIELD, name, "acc", "J");
        break;
    }
    mv.visitLabel(ret);
    mv.visitInsn(RETURN);
    mv.visitMaxs(0, 0);
    mv.visitEnd();
  }

  /** Pushes {@code this.<field>.apply(local v)} for a {@code Function}-typed terminal field. */
  private static void applyFunction(MethodVisitor mv, String name, String field, int v) {
    mv.visitVarInsn(ALOAD, 0);
    mv.visitFieldInsn(GETFIELD, name, field, FUNCTION);
    mv.visitVarInsn(ALOAD, v);
    mv.visitMethodInsn(
        INVOKEINTERFACE,
        "java/util/function/Function",
        "apply",
        "(Ljava/lang/Object;)Ljava/lang/Object;",
        true);
  }

  private static void genFuse(ClassWriter cw, String name, StreamShape shape) {
    Terminal t = shape.terminal;
    String desc = shape.indyDesc();
    MethodVisitor mv = cw.visitMethod(ACC_STATIC, "fuse", desc, null, null);
    mv.visitCode();
    int nOps = shape.ops.size();
    String termArg = t.argDesc();
    int termSlot = 1 + nOps, nTerm = t.fusedArgCount();
    int k = termSlot + nTerm, sp = k + 1, str = k + 1, n = k + 2, idx = k + 3;
    Type ret = Type.getReturnType(desc);

    // Fallback: apply the original terminal to the real stream (ops were already applied in place).
    Label fused = new Label();
    mv.visitVarInsn(ALOAD, 0);
    mv.visitTypeInsn(INSTANCEOF, FALLBACK);
    mv.visitJumpInsn(IFEQ, fused);
    mv.visitVarInsn(ALOAD, 0);
    mv.visitTypeInsn(CHECKCAST, FALLBACK);
    mv.visitFieldInsn(GETFIELD, FALLBACK, "stream", "Ljava/util/stream/BaseStream;");
    mv.visitTypeInsn(CHECKCAST, t.in.owner);
    pushTerminalArg(mv, t, termSlot, termArg);
    mv.visitMethodInsn(INVOKEINTERFACE, t.in.owner, t.name, t.desc, true);
    mv.visitInsn(ret.getOpcode(IRETURN));
    mv.visitLabel(fused);

    // A null collector function fails inside the JDK's own lambda, on the first element only.
    // Replay the original pipeline so that failure (or its absence) stays identical.
    Label replay = null;
    if (t.collectorDesc != null) {
      replay = new Label();
      for (int i = 0; i < nTerm; i++) {
        mv.visitVarInsn(ALOAD, termSlot + i);
        mv.visitJumpInsn(IFNULL, replay);
      }
    }

    // Terminal-op null checks happen when the JDK creates the terminal op, before traversal.
    if (t == Terminal.ANY_MATCH
        || t == Terminal.ALL_MATCH
        || t == Terminal.NONE_MATCH
        || t == Terminal.FOR_EACH) {
      mv.visitVarInsn(ALOAD, termSlot);
      mv.visitMethodInsn(
          INVOKESTATIC,
          "java/util/Objects",
          "requireNonNull",
          "(Ljava/lang/Object;)Ljava/lang/Object;",
          false);
      mv.visitInsn(POP);
    }
    mv.visitTypeInsn(NEW, name);
    mv.visitInsn(DUP);
    mv.visitMethodInsn(INVOKESPECIAL, name, "<init>", "()V", false);
    mv.visitVarInsn(ASTORE, k);
    for (int i = 0; i < nOps; i++) {
      mv.visitVarInsn(ALOAD, k);
      mv.visitVarInsn(ALOAD, 1 + i);
      mv.visitFieldInsn(PUTFIELD, name, "f" + i, shape.ops.get(i).argDesc());
    }
    String[][] fields = termFields(t);
    for (int i = 0; i < fields.length; i++) {
      mv.visitVarInsn(ALOAD, k);
      mv.visitVarInsn(ALOAD, termSlot + i);
      mv.visitFieldInsn(PUTFIELD, name, fields[i][0], fields[i][1]);
    }

    if (shape.source == Source.COLLECTION) {
      mv.visitVarInsn(ALOAD, 0);
      mv.visitMethodInsn(
          INVOKESTATIC, FUSE, "spliterator", "(Ljava/lang/Object;)Ljava/util/Spliterator;", false);
      mv.visitVarInsn(ASTORE, sp);
      // AbstractPipeline.copyInto: begin(spliterator.getExactSizeIfKnown()) binds a late-binding
      // spliterator first
      mv.visitVarInsn(ALOAD, sp);
      mv.visitMethodInsn(
          INVOKEINTERFACE, "java/util/Spliterator", "getExactSizeIfKnown", "()J", true);
      mv.visitInsn(POP2);
      initContainer(mv, name, t, k);
      if (!t.shortCircuit) {
        mv.visitVarInsn(ALOAD, sp);
        mv.visitVarInsn(ALOAD, k);
        mv.visitMethodInsn(
            INVOKEINTERFACE,
            "java/util/Spliterator",
            "forEachRemaining",
            "(Ljava/util/function/Consumer;)V",
            true);
      } else { // ReferencePipeline.forEachWithCancel
        Label loop = new Label(), done = new Label();
        mv.visitLabel(loop);
        mv.visitVarInsn(ALOAD, k);
        mv.visitFieldInsn(GETFIELD, name, flag(t), "Z");
        mv.visitJumpInsn(IFNE, done);
        mv.visitVarInsn(ALOAD, sp);
        mv.visitVarInsn(ALOAD, k);
        mv.visitMethodInsn(
            INVOKEINTERFACE,
            "java/util/Spliterator",
            "tryAdvance",
            "(Ljava/util/function/Consumer;)Z",
            true);
        mv.visitJumpInsn(IFNE, loop);
        mv.visitLabel(done);
      }
    } else { // String.chars(): immutable source, a charAt loop is the same traversal
      initContainer(mv, name, t, k);
      mv.visitVarInsn(ALOAD, 0);
      mv.visitTypeInsn(CHECKCAST, "java/lang/String");
      mv.visitVarInsn(ASTORE, str);
      mv.visitVarInsn(ALOAD, str);
      mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/String", "length", "()I", false);
      mv.visitVarInsn(ISTORE, n);
      mv.visitInsn(ICONST_0);
      mv.visitVarInsn(ISTORE, idx);
      Label loop = new Label(), done = new Label();
      mv.visitLabel(loop);
      mv.visitVarInsn(ILOAD, idx);
      mv.visitVarInsn(ILOAD, n);
      mv.visitJumpInsn(IF_ICMPGE, done);
      if (t.shortCircuit) {
        mv.visitVarInsn(ALOAD, k);
        mv.visitFieldInsn(GETFIELD, name, flag(t), "Z");
        mv.visitJumpInsn(IFNE, done);
      }
      mv.visitVarInsn(ALOAD, k);
      mv.visitVarInsn(ALOAD, str);
      mv.visitVarInsn(ILOAD, idx);
      mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/String", "charAt", "(I)C", false);
      mv.visitMethodInsn(INVOKEVIRTUAL, name, "step", "(I)V", false);
      mv.visitIincInsn(idx, 1);
      mv.visitJumpInsn(GOTO, loop);
      mv.visitLabel(done);
    }

    switch (t) {
      case TO_LIST:
        mv.visitVarInsn(ALOAD, k);
        mv.visitFieldInsn(GETFIELD, name, "out", "Ljava/util/List;");
        mv.visitInsn(ARETURN);
        break;
      case TO_SET:
        mv.visitVarInsn(ALOAD, k);
        mv.visitFieldInsn(GETFIELD, name, "out", "Ljava/util/Set;");
        mv.visitInsn(ARETURN);
        break;
      case JOINING:
        mv.visitVarInsn(ALOAD, k);
        mv.visitFieldInsn(GETFIELD, name, "out", "Ljava/lang/StringBuilder;");
        mv.visitMethodInsn(
            INVOKEVIRTUAL, "java/lang/StringBuilder", "toString", "()Ljava/lang/String;", false);
        mv.visitInsn(ARETURN);
        break;
      case GROUPING_BY:
      case TO_MAP:
        mv.visitVarInsn(ALOAD, k);
        mv.visitFieldInsn(GETFIELD, name, "out", "Ljava/util/Map;");
        mv.visitInsn(ARETURN);
        break;
      case ANY_MATCH:
        mv.visitVarInsn(ALOAD, k);
        mv.visitFieldInsn(GETFIELD, name, "stop", "Z");
        mv.visitInsn(IRETURN);
        break;
      case ALL_MATCH:
      case NONE_MATCH:
        mv.visitVarInsn(ALOAD, k);
        mv.visitFieldInsn(GETFIELD, name, "stop", "Z");
        mv.visitInsn(ICONST_1);
        mv.visitInsn(IXOR);
        mv.visitInsn(IRETURN);
        break;
      case FIND_FIRST:
      case FIND_ANY:
        {
          Label empty = new Label();
          mv.visitVarInsn(ALOAD, k);
          mv.visitFieldInsn(GETFIELD, name, "hasValue", "Z");
          mv.visitJumpInsn(IFEQ, empty);
          mv.visitVarInsn(ALOAD, k);
          mv.visitFieldInsn(GETFIELD, name, "value", "Ljava/lang/Object;");
          mv.visitMethodInsn(
              INVOKESTATIC,
              "java/util/Optional",
              "of",
              "(Ljava/lang/Object;)Ljava/util/Optional;",
              false);
          mv.visitInsn(ARETURN);
          mv.visitLabel(empty);
          mv.visitMethodInsn(
              INVOKESTATIC, "java/util/Optional", "empty", "()Ljava/util/Optional;", false);
          mv.visitInsn(ARETURN);
          break;
        }
      case FOR_EACH:
        mv.visitInsn(RETURN);
        break;
      case SUM_INT:
        mv.visitVarInsn(ALOAD, k);
        mv.visitFieldInsn(GETFIELD, name, "acc", "I");
        mv.visitInsn(IRETURN);
        break;
      case SUM_LONG:
        mv.visitVarInsn(ALOAD, k);
        mv.visitFieldInsn(GETFIELD, name, "acc", "J");
        mv.visitInsn(LRETURN);
        break;
    }
    if (replay != null) {
      // the source's stream (the head created at the original point, or a new one for a trusted
      // collection, whose stream() has no side effects); the ops' null checks already ran in place,
      // so this repeats exactly what the original code would do
      mv.visitLabel(replay);
      mv.visitVarInsn(ALOAD, 0);
      mv.visitMethodInsn(
          INVOKESTATIC, FUSE, "stream", "(Ljava/lang/Object;)Ljava/util/stream/BaseStream;", false);
      mv.visitTypeInsn(CHECKCAST, "java/util/stream/Stream");
      for (int i = 0; i < nOps; i++) {
        Op op = shape.ops.get(i);
        mv.visitVarInsn(ALOAD, 1 + i);
        mv.visitMethodInsn(INVOKEINTERFACE, op.in.owner, op.name, op.desc, true);
      }
      pushTerminalArg(mv, t, termSlot, termArg);
      mv.visitMethodInsn(INVOKEINTERFACE, t.in.owner, t.name, t.desc, true);
      mv.visitInsn(ARETURN);
    }
    mv.visitMaxs(0, 0);
    mv.visitEnd();
  }

  /** Pushes the original terminal's argument, rebuilding a removed collector from its factory. */
  private static void pushTerminalArg(MethodVisitor mv, Terminal t, int termSlot, String arg) {
    if (t.collectorDesc != null) {
      for (int i = 0; i < t.fusedArgCount(); i++) {
        mv.visitVarInsn(ALOAD, termSlot + i);
      }
      mv.visitMethodInsn(
          INVOKESTATIC, "java/util/stream/Collectors", t.collectorName, t.collectorDesc, false);
    } else if (arg != null) {
      mv.visitVarInsn(ALOAD, termSlot);
    }
  }

  /** Collector supplier, called at begin() in the JDK (after the spliterator is bound). */
  private static void initContainer(MethodVisitor mv, String name, Terminal t, int k) {
    String cls, field;
    switch (t) {
      case TO_LIST:
        cls = "java/util/ArrayList";
        field = "Ljava/util/List;";
        break;
      case TO_SET:
        cls = "java/util/HashSet";
        field = "Ljava/util/Set;";
        break;
      case JOINING:
        cls = "java/lang/StringBuilder";
        field = "Ljava/lang/StringBuilder;";
        break;
      case GROUPING_BY:
      case TO_MAP:
        cls = "java/util/HashMap";
        field = "Ljava/util/Map;";
        break;
      default:
        return;
    }
    mv.visitVarInsn(ALOAD, k);
    mv.visitTypeInsn(NEW, cls);
    mv.visitInsn(DUP);
    mv.visitMethodInsn(INVOKESPECIAL, cls, "<init>", "()V", false);
    mv.visitFieldInsn(PUTFIELD, name, "out", field);
  }
}
