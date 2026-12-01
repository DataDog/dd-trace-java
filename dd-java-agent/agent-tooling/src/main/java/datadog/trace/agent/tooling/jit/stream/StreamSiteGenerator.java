package datadog.trace.agent.tooling.jit.stream;

import static org.objectweb.asm.Opcodes.ACC_FINAL;
import static org.objectweb.asm.Opcodes.ACC_PUBLIC;
import static org.objectweb.asm.Opcodes.ACC_STATIC;
import static org.objectweb.asm.Opcodes.ACC_SUPER;
import static org.objectweb.asm.Opcodes.ALOAD;
import static org.objectweb.asm.Opcodes.ARETURN;
import static org.objectweb.asm.Opcodes.ASTORE;
import static org.objectweb.asm.Opcodes.CHECKCAST;
import static org.objectweb.asm.Opcodes.DSTORE;
import static org.objectweb.asm.Opcodes.DUP;
import static org.objectweb.asm.Opcodes.GETFIELD;
import static org.objectweb.asm.Opcodes.GOTO;
import static org.objectweb.asm.Opcodes.IADD;
import static org.objectweb.asm.Opcodes.ICONST_0;
import static org.objectweb.asm.Opcodes.ICONST_1;
import static org.objectweb.asm.Opcodes.IFEQ;
import static org.objectweb.asm.Opcodes.IFNE;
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
  private static final String FALLBACK = "datadog/trace/bootstrap/jit/StreamFusion$Fallback";

  static byte[] generate(String name, StreamShape shape) {
    ClassWriter cw =
        new ClassWriter(ClassWriter.COMPUTE_FRAMES) {
          @Override
          protected String getCommonSuperClass(String a, String b) {
            return "java/lang/Object";
          }
        };
    boolean coll = shape.source == Source.COLLECTION;
    cw.visit(
        V1_8,
        ACC_FINAL | ACC_SUPER,
        name,
        null,
        "java/lang/Object",
        coll ? new String[] {"java/util/function/Consumer"} : null);
    for (int i = 0; i < shape.ops.size(); i++)
      cw.visitField(0, "f" + i, shape.ops.get(i).argDesc(), null, null).visitEnd();
    Terminal t = shape.terminal;
    String termArg = termArgDesc(t);
    if (termArg != null) cw.visitField(0, "t", termArg, null, null).visitEnd();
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
    cw.visitEnd();
    return cw.toByteArray();
  }

  private static String termArgDesc(Terminal t) {
    String d = t.desc;
    if (t == Terminal.TO_LIST || t == Terminal.TO_SET || t == Terminal.JOINING)
      return null; // collector unused when fused
    return d.startsWith("()") ? null : d.substring(1, d.indexOf(')'));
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

  private static void genFuse(ClassWriter cw, String name, StreamShape shape) {
    Terminal t = shape.terminal;
    String desc = shape.indyDesc();
    MethodVisitor mv = cw.visitMethod(ACC_STATIC, "fuse", desc, null, null);
    mv.visitCode();
    int nOps = shape.ops.size();
    String termArg = t.desc.startsWith("()") ? null : t.desc.substring(1, t.desc.indexOf(')'));
    int termSlot = 1 + nOps;
    int k = termSlot + (termArg != null ? 1 : 0), sp = k + 1, str = k + 1, n = k + 2, idx = k + 3;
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
    if (termArg != null) mv.visitVarInsn(ALOAD, termSlot);
    mv.visitMethodInsn(INVOKEINTERFACE, t.in.owner, t.name, t.desc, true);
    mv.visitInsn(ret.getOpcode(IRETURN));
    mv.visitLabel(fused);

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
    String stored = termArgDesc(t);
    if (stored != null) {
      mv.visitVarInsn(ALOAD, k);
      mv.visitVarInsn(ALOAD, termSlot);
      mv.visitFieldInsn(PUTFIELD, name, "t", stored);
    }

    if (shape.source == Source.COLLECTION) {
      mv.visitVarInsn(ALOAD, 0);
      mv.visitTypeInsn(CHECKCAST, "java/util/Collection");
      mv.visitMethodInsn(
          INVOKEINTERFACE,
          "java/util/Collection",
          "spliterator",
          "()Ljava/util/Spliterator;",
          true);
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
    mv.visitMaxs(0, 0);
    mv.visitEnd();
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
