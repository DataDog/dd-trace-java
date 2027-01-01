package datadog.trace.civisibility.coverage.file.instrumentation;

import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

public class CoverageUtils {
  /**
   * Returns {@code true} if {@code methodName} is a JVM constructor ({@code <init>}), static class
   * initializer ({@code <clinit>}), or Scala compiler-generated constructor/trait initializer
   * ({@code $init$}, trait {@code val} setter {@code *$_setter_$*_$eq}, or default constructor
   * parameter helper {@code $lessinit$greater$default$*}).
   */
  public static boolean isConstructorOrInitializer(String methodName) {
    if (methodName == null) {
      return false;
    }
    return "<init>".equals(methodName)
        || "<clinit>".equals(methodName)
        || "$init$".equals(methodName)
        || (methodName.contains("$_setter_$") && methodName.endsWith("_$eq"))
        || methodName.startsWith("$lessinit$greater$default$");
  }

  public static void insertCoverageProbe(String className, MethodVisitor mv) {
    String typeDescriptor = 'L' + className + ';';
    Type type = Type.getType(typeDescriptor);
    mv.visitLdcInsn(type);

    mv.visitMethodInsn(
        Opcodes.INVOKESTATIC,
        "datadog/trace/api/civisibility/coverage/CoveragePerTestBridge",
        "recordCoverage",
        "(Ljava/lang/Class;)V",
        false
    );
  }
}
