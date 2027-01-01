package datadog.trace.agent.tooling.bytebuddy.reqctx;

import static net.bytebuddy.matcher.ElementMatchers.named;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.trace.advice.ActiveRequestContext;
import datadog.trace.advice.RequiresRequestContext;
import datadog.trace.api.gateway.RequestContext;
import datadog.trace.api.gateway.RequestContextSlot;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.Java8BytecodeBridge;
import datadog.trace.test.util.DDJavaSpecification;
import java.lang.reflect.Method;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.ClassFileVersion;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.asm.AsmVisitorWrapper;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.dynamic.ClassFileLocator;
import net.bytebuddy.dynamic.DynamicType;
import net.bytebuddy.dynamic.loading.ClassLoadingStrategy;
import net.bytebuddy.implementation.FixedValue;
import net.bytebuddy.jar.asm.ClassReader;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.jar.asm.Type;
import net.bytebuddy.pool.TypePool;
import org.tabletest.junit.TableTest;

class RequestContextBytecodeForkedTest extends DDJavaSpecification {
  @TableTest({
    "Scenario      | slot   | version",
    "AppSec Java 6 | APPSEC | 6      ",
    "AppSec Java 7 | APPSEC | 7      ",
    "AppSec Java 8 | APPSEC | 8      ",
    "IAST Java 6   | IAST   | 6      ",
    "IAST Java 7   | IAST   | 7      ",
    "IAST Java 8   | IAST   | 8      "
  })
  void generatedAdviceUsesAClassBridgeAndChecksRequestContext(RequestContextSlot slot, int version)
      throws Exception {
    Class<?> advice = slot == RequestContextSlot.APPSEC ? AppsecAdvice.class : IastAdvice.class;
    ClassFileLocator original = ClassFileLocator.ForClassLoader.of(getClass().getClassLoader());
    TypeDescription adviceType = TypePool.Default.of(original).describe(advice.getName()).resolve();
    byte[] rewritten =
        new ByteBuddy()
            .redefine(adviceType, original)
            .visit(new InjectRequestContextVisitorWrapper())
            .make()
            .getBytes();
    ClassFileLocator locator =
        new ClassFileLocator.Compound(
            ClassFileLocator.Simple.of(advice.getName(), rewritten), original);
    TypeDescription description = TypePool.Default.of(locator).describe(advice.getName()).resolve();
    DynamicType.Unloaded<?> target =
        new ByteBuddy(ClassFileVersion.ofJavaVersion(version))
            .subclass(Object.class)
            .defineMethod("call", Object.class, Opcodes.ACC_PUBLIC)
            .intercept(FixedValue.nullValue())
            .visit(Advice.to(description, locator).on(named("call")))
            .visit(new AsmVisitorWrapper.ForDeclaredMethods().writerFlags(ClassWriter.COMPUTE_MAXS))
            .make();

    assertClassBridgeInvocations(target.getBytes());

    Object instance =
        target
            .load(getClass().getClassLoader(), ClassLoadingStrategy.Default.WRAPPER)
            .getLoaded()
            .getDeclaredConstructor()
            .newInstance();
    Method call = instance.getClass().getMethod("call");
    assertNull(call.invoke(instance));
    AgentSpan span = mock(AgentSpan.class, CALLS_REAL_METHODS);
    try (ContextScope ignored = span.attach()) {
      assertNull(call.invoke(instance));
      RequestContext requestContext = mock(RequestContext.class);
      when(span.getRequestContext()).thenReturn(requestContext);
      assertNull(call.invoke(instance));
      when(requestContext.getData(slot)).thenReturn(new Object());
      assertSame(requestContext, call.invoke(instance));
    }
    assertSame(Context.root(), Context.current());
  }

  private static void assertClassBridgeInvocations(byte[] bytecode) {
    BridgeInvocationVisitor visitor = new BridgeInvocationVisitor();
    new ClassReader(bytecode)
        .accept(
            new ClassVisitor(Opcodes.ASM9) {
              @Override
              public MethodVisitor visitMethod(
                  int access,
                  String name,
                  String descriptor,
                  String signature,
                  String[] exceptions) {
                return visitor;
              }
            },
            0);
    assertTrue(visitor.bridgeCalls > 0);
  }

  private static final class BridgeInvocationVisitor extends MethodVisitor {
    private int bridgeCalls;

    private BridgeInvocationVisitor() {
      super(Opcodes.ASM9);
    }

    @Override
    public void visitMethodInsn(
        int opcode, String owner, String name, String descriptor, boolean isInterface) {
      if (opcode == Opcodes.INVOKESTATIC) {
        assertFalse(isInterface, "Static interface invocation: " + owner + "." + name + descriptor);
      }
      if (name.equals("currentSpan")) {
        assertEquals(Opcodes.INVOKESTATIC, opcode);
        assertEquals(Type.getInternalName(Java8BytecodeBridge.class), owner);
        assertEquals("()" + Type.getDescriptor(AgentSpan.class), descriptor);
        assertFalse(isInterface);
        bridgeCalls++;
      }
    }
  }

  @RequiresRequestContext(RequestContextSlot.APPSEC)
  public static class AppsecAdvice {
    @Advice.OnMethodExit
    public static void exit(
        @Advice.Return(readOnly = false) Object result,
        @ActiveRequestContext RequestContext context) {
      result = context;
    }
  }

  @RequiresRequestContext(RequestContextSlot.IAST)
  public static class IastAdvice {
    @Advice.OnMethodExit
    public static void exit(
        @Advice.Return(readOnly = false) Object result,
        @ActiveRequestContext RequestContext context) {
      result = context;
    }
  }
}
