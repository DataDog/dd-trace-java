package datadog.smoketest;

import static datadog.smoketest.backend.AgentBackend.testAgent;
import static java.util.Collections.singletonMap;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.context.Context;
import datadog.context.ContextKey;
import datadog.context.ContextScope;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.bootstrap.instrumentation.api.Baggage;
import datadog.trace.test.util.PollingConditions;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Scope;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ServiceLoader;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

class TranslatedExtensionContextSmokeTest {
  private static final String MODULE = "test.extension.ContextModule";
  private static final String OTEL_SPAN = "io/opentelemetry/api/trace/Span";
  private static final String OTEL_SCOPE = "io/opentelemetry/context/Scope";
  private static final String OTEL_CONTEXT = "io/opentelemetry/context/Context";
  private static final String OTEL_KEY = "io/opentelemetry/context/ContextKey";

  @RegisterExtension
  static final SmokeCliApp app =
      SmokeCliApp.named("translated-extension-context")
          .mainClass(Probe.class)
          .jvmArgs("-Ddd.trace.otel.enabled=true", "-Ddd.trace.scope.iteration.keep.alive=1")
          .backend(testAgent())
          .skipTelemetryCheck()
          .build();

  @Test
  void translatedExtensionUsesPackagedShadedApis() {
    app.assertCompletesWithValue(30, SECONDS, 0);
  }

  public static class Probe {
    public static void main(String[] args) throws Exception {
      Path extensionJar = Files.createTempFile("context-extension", ".jar");
      try {
        try (OutputStream out = Files.newOutputStream(extensionJar);
            JarOutputStream jar = new JarOutputStream(out)) {
          jar.putNextEntry(new JarEntry(MODULE.replace('.', '/') + ".class"));
          jar.write(extensionClass());
          jar.closeEntry();
          jar.putNextEntry(
              new JarEntry(
                  "META-INF/services/io.opentelemetry.javaagent.extension.instrumentation.InstrumentationModule"));
          jar.write(MODULE.getBytes(StandardCharsets.UTF_8));
          jar.closeEntry();
        }
        ClassLoader agent = AgentTracer.get().getClass().getClassLoader();
        Class<?> moduleType = agent.loadClass("datadog.trace.agent.tooling.InstrumenterModule");
        Class<?> finder = agent.loadClass("datadog.trace.agent.tooling.ExtensionFinder");
        assertTrue(
            (Boolean)
                finder
                    .getMethod("findExtensions", String.class, Class[].class)
                    .invoke(null, extensionJar.toString(), new Class<?>[] {moduleType}));
        ClassLoader extended =
            (ClassLoader)
                agent
                    .loadClass("datadog.trace.agent.tooling.Utils")
                    .getMethod("getExtendedClassLoader")
                    .invoke(null);
        Object module = null;
        for (Object candidate : ServiceLoader.load(moduleType, extended)) {
          if (candidate.getClass().getName().equals(MODULE)) {
            module = candidate;
            break;
          }
        }
        assertNotNull(module);
        assertEquals("otel.context-extension", moduleType.getMethod("name").invoke(module));
        assertNotNull(moduleType.getMethod("getInstrumentationMuzzle").invoke(module));
        Method current = module.getClass().getMethod("currentSpan");
        assertEquals(
            "datadog.trace.bootstrap.otel.api.trace.Span", current.getReturnType().getName());
        Method makeCurrent = module.getClass().getMethod("makeCurrent", current.getReturnType());
        assertEquals(
            "datadog.trace.bootstrap.otel.context.Scope", makeCurrent.getReturnType().getName());
        exerciseLiveContext(current, makeCurrent);
        exerciseOverdueContext(current, makeCurrent);
        assertSame(Context.root(), Context.current());
        System.out.println("Translated extension context checks passed");
      } finally {
        Files.deleteIfExists(extensionJar);
      }
    }

    private static void exerciseLiveContext(Method current, Method makeCurrent) throws Exception {
      ContextKey<String> custom = ContextKey.named("extension-custom");
      io.opentelemetry.context.ContextKey<String> otelKey =
          io.opentelemetry.context.ContextKey.named("extension-otel-custom");
      AgentSpan parent = AgentTracer.startSpan("test", "extension-parent");
      try (ContextScope ignored =
              parent
                  .with(Baggage.create(singletonMap("customer", "live")))
                  .with(custom, "live")
                  .attach();
          Scope outer =
              io.opentelemetry.context.Context.current().with(otelKey, "outer").makeCurrent()) {
        Context.setCaptureEnabled(false);
        assertCurrentSpan(current, parent);
        Span child =
            GlobalOpenTelemetry.getTracer("extension-context")
                .spanBuilder("extension-child")
                .startSpan();
        try (Scope childScope = child.makeCurrent()) {
          AgentSpan activeChild = AgentSpan.current();
          assertNotNull(activeChild);
          try (AutoCloseable translated =
              (AutoCloseable) makeCurrent.invoke(null, current.invoke(null))) {
            assertCurrentSpan(current, activeChild);
            assertEquals(
                Long.parseUnsignedLong(child.getSpanContext().getSpanId(), 16),
                activeChild.getSpanId());
            assertEquals("live", Context.current().get(custom));
            assertEquals(
                "live", io.opentelemetry.api.baggage.Baggage.current().getEntryValue("customer"));
            assertEquals("outer", io.opentelemetry.context.Context.current().get(otelKey));
            assertFalse(Context.isCaptureEnabled());
            try (Scope inner =
                io.opentelemetry.context.Context.current().with(otelKey, "inner").makeCurrent()) {
              assertEquals("inner", io.opentelemetry.context.Context.current().get(otelKey));
              assertFalse(Context.isCaptureEnabled());
            }
            assertEquals("outer", io.opentelemetry.context.Context.current().get(otelKey));
          }
        } finally {
          child.end();
        }
        assertCurrentSpan(current, parent);
        assertFalse(Context.isCaptureEnabled());
      } finally {
        parent.finish();
      }
      assertTrue(Context.isCaptureEnabled());
      assertNull(AgentSpan.current());
    }

    private static void exerciseOverdueContext(Method current, Method makeCurrent)
        throws Exception {
      ContextKey<String> custom = ContextKey.named("overdue-extension-custom");
      AgentSpan overdue = AgentTracer.startSpan("test", "extension-iteration", 1);
      ContextScope iteration =
          AgentTracer.get()
              .activateNext(
                  overdue
                      .with(Baggage.create(singletonMap("customer", "overdue")))
                      .with(custom, "overdue"));
      Context.setCaptureEnabled(false);
      try {
        new PollingConditions(10)
            .delay(0.01)
            .eventually(() ->
                assertNull(
                    AgentSpan.current(), "The real iteration cleaner marked the scope overdue"));
        assertNull(Context.current().get(custom));
        assertNull(Baggage.fromContext(Context.current()));
        assertTrue(Context.isCaptureEnabled());
        Span next =
            GlobalOpenTelemetry.getTracer("extension-context")
                .spanBuilder("extension-after-overdue")
                .startSpan();
        try (Scope ignored = next.makeCurrent();
            AutoCloseable translated =
                (AutoCloseable) makeCurrent.invoke(null, current.invoke(null))) {
          assertCurrentSpan(current, AgentSpan.current());
          assertNotEquals(
              overdue.getTraceId().toString(), AgentSpan.current().getTraceId().toString());
          assertNull(Context.current().get(custom));
          assertNull(Baggage.fromContext(Context.current()));
        } finally {
          next.end();
        }
        assertSame(Context.root(), Context.current());
      } finally {
        iteration.close();
      }
    }

    private static void assertCurrentSpan(Method current, AgentSpan expected) throws Exception {
      Object shaded = current.invoke(null);
      Object spanContext = current.getReturnType().getMethod("getSpanContext").invoke(shaded);
      String id =
          (String)
              Class.forName(
                      "datadog.trace.bootstrap.otel.api.trace.SpanContext",
                      false,
                      current.getReturnType().getClassLoader())
                  .getMethod("getSpanId")
                  .invoke(spanContext);
      assertEquals(expected.getSpanId(), Long.parseUnsignedLong(id, 16));
      assertEquals(
          expected.getSpanId(),
          Long.parseUnsignedLong(Span.current().getSpanContext().getSpanId(), 16));
    }

    private static byte[] extensionClass() {
      ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
      String parent = "io/opentelemetry/javaagent/extension/instrumentation/InstrumentationModule";
      writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, MODULE.replace('.', '/'), null, parent, null);
      MethodVisitor method = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
      method.visitCode();
      method.visitVarInsn(Opcodes.ALOAD, 0);
      method.visitLdcInsn("context-extension");
      method.visitInsn(Opcodes.ICONST_0);
      method.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/String");
      method.visitMethodInsn(
          Opcodes.INVOKESPECIAL,
          parent,
          "<init>",
          "(Ljava/lang/String;[Ljava/lang/String;)V",
          false);
      method.visitInsn(Opcodes.RETURN);
      method.visitMaxs(0, 0);
      method.visitEnd();
      method =
          writer.visitMethod(
              Opcodes.ACC_PUBLIC, "typeInstrumentations", "()Ljava/util/List;", null, null);
      method.visitCode();
      method.visitMethodInsn(
          Opcodes.INVOKESTATIC, "java/util/Collections", "emptyList", "()Ljava/util/List;", false);
      method.visitInsn(Opcodes.ARETURN);
      method.visitMaxs(0, 0);
      method.visitEnd();
      method =
          writer.visitMethod(
              Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
              "currentSpan",
              "()L" + OTEL_SPAN + ";",
              null,
              null);
      method.visitCode();
      method.visitMethodInsn(
          Opcodes.INVOKESTATIC, OTEL_SPAN, "current", "()L" + OTEL_SPAN + ";", true);
      method.visitInsn(Opcodes.ARETURN);
      method.visitMaxs(0, 0);
      method.visitEnd();
      method =
          writer.visitMethod(
              Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
              "makeCurrent",
              "(L" + OTEL_SPAN + ";)L" + OTEL_SCOPE + ";",
              null,
              null);
      method.visitCode();
      method.visitVarInsn(Opcodes.ALOAD, 0);
      method.visitMethodInsn(
          Opcodes.INVOKEINTERFACE, OTEL_SPAN, "makeCurrent", "()L" + OTEL_SCOPE + ";", true);
      method.visitInsn(Opcodes.ARETURN);
      method.visitMaxs(0, 0);
      method.visitEnd();
      method =
          writer.visitMethod(
              Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
              "currentValue",
              "(L" + OTEL_KEY + ";)Ljava/lang/Object;",
              null,
              null);
      method.visitCode();
      method.visitMethodInsn(
          Opcodes.INVOKESTATIC, OTEL_CONTEXT, "current", "()L" + OTEL_CONTEXT + ";", true);
      method.visitVarInsn(Opcodes.ALOAD, 0);
      method.visitMethodInsn(
          Opcodes.INVOKEINTERFACE,
          OTEL_CONTEXT,
          "get",
          "(L" + OTEL_KEY + ";)Ljava/lang/Object;",
          true);
      method.visitInsn(Opcodes.ARETURN);
      method.visitMaxs(0, 0);
      method.visitEnd();
      writer.visitEnd();
      return writer.toByteArray();
    }
  }
}
