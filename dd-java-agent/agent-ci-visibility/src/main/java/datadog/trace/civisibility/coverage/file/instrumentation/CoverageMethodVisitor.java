package datadog.trace.civisibility.coverage.file.instrumentation;

import java.util.function.Predicate;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

public class CoverageMethodVisitor extends MethodVisitor {
  private final String className;
  private final Predicate<String> instrumentationFilter;
  private final boolean recordMethodEntry;
  private boolean probeInserted;

  protected CoverageMethodVisitor(
      MethodVisitor mv,
      String className,
      Predicate<String> instrumentationFilter
  ) {
    this(mv, className, instrumentationFilter, true);
  }

  protected CoverageMethodVisitor(
      MethodVisitor mv,
      String className,
      Predicate<String> instrumentationFilter,
      boolean recordMethodEntry
  ) {
    super(Opcodes.ASM9, mv);
    this.className = className;
    this.instrumentationFilter = instrumentationFilter;
    this.recordMethodEntry = recordMethodEntry;
  }

  @Override
  public void visitCode() {
    mv.visitCode();
    if (recordMethodEntry) {
      CoverageUtils.insertCoverageProbe(className, mv);
      probeInserted = true;
    }
  }

  @Override
  public void visitMaxs(int maxStack, int maxLocals) {
    mv.visitMaxs(probeInserted ? maxStack + 2 : maxStack, maxLocals);
  }

  @Override
  public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
    if (instrumentationFilter.test(owner)
        && /* do not insert probe if a class accesses its own field */ !className.equals(owner)
        && (recordMethodEntry || !isOwnCompanionModuleField(owner, name))) {
      CoverageUtils.insertCoverageProbe(owner, mv);
      probeInserted = true;
    }
    mv.visitFieldInsn(opcode, owner, name, descriptor);
  }

  private boolean isOwnCompanionModuleField(String owner, String name) {
    return "MODULE$".equals(name)
        && owner.length() == className.length() + 1
        && owner.startsWith(className)
        && owner.charAt(className.length()) == '$';
  }
}
