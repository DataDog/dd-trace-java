package datadog.trace.civisibility.coverage.file.instrumentation;

import java.util.function.Predicate;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

public class CoverageClassVisitor extends ClassVisitor {
  private final Predicate<String> instrumentationFilter;
  private final boolean excludeConstructors;
  private String className;

  protected CoverageClassVisitor(ClassVisitor cv, Predicate<String> instrumentationFilter) {
    this(cv, instrumentationFilter, false);
  }

  protected CoverageClassVisitor(
      ClassVisitor cv,
      Predicate<String> instrumentationFilter,
      boolean excludeConstructors
  ) {
    super(Opcodes.ASM9, cv);
    this.instrumentationFilter = instrumentationFilter;
    this.excludeConstructors = excludeConstructors;
  }

  @Override
  public void visit(
      int version,
      int access,
      String name,
      String signature,
      String superName,
      String[] interfaces
  ) {
    this.className = name;
    cv.visit(version, access, name, signature, superName, interfaces);
  }

  @Override
  public MethodVisitor visitMethod(
      int access,
      String name,
      String descriptor,
      String signature,
      String[] exceptions
  ) {
    MethodVisitor mv = cv.visitMethod(access, name, descriptor, signature, exceptions);
    if (mv == null) {
      return null;
    }
    boolean recordMethodEntry =
        !(excludeConstructors && CoverageUtils.isConstructorOrInitializer(name));
    return new CoverageMethodVisitor(mv, className, instrumentationFilter, recordMethodEntry);
  }
}
