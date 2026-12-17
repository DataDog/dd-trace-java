package datadog.trace.instrumentation.kafka_clients38;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Collections.singletonMap;
import static net.bytebuddy.matcher.ElementMatchers.isDeclaredBy;
import static net.bytebuddy.matcher.ElementMatchers.isTypeInitializer;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import datadog.trace.bootstrap.instrumentation.api.AgentPropagation.ContextVisitor;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.MutableCallSite;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.LinkedHashMap;
import java.util.Map;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.asm.AsmVisitorWrapper;
import net.bytebuddy.asm.MemberSubstitution;
import net.bytebuddy.dynamic.loading.ClassLoadingStrategy;
import org.apache.kafka.common.header.Headers;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.tabletest.junit.TableTest;

public class RecordHeaderInitializationFailureForkedTest {
  @TableTest({
    "Scenario               | Fail construction",
    "call-site construction | true             ",
    "dynamic invoker        | false            "
  })
  void usesKafkaAccessorsAfterStaticInitializationFails(boolean failConstruction) throws Exception {
    int attempts = FailingSetup.attempts;
    Class<?> accessClass =
        new ByteBuddy()
            .redefine(RecordHeaderAccess.class)
            .visit(failSetup(failConstruction))
            .make()
            .include(new ByteBuddy().redefine(TextMapExtractAdapter.class).make())
            .load(getClass().getClassLoader(), ClassLoadingStrategy.Default.CHILD_FIRST)
            .getLoaded();
    Method needsInitialization = accessClass.getMethod("needsInitialization");
    Method initialize = accessClass.getMethod("initialize", MethodHandles.Lookup.class);
    Method get = accessClass.getDeclaredMethod("get");
    get.setAccessible(true);

    // This is the first touch made by the metadata advice. It must leave the class usable.
    assertFalse((boolean) needsInitialization.invoke(null));
    @SuppressWarnings("unchecked")
    ContextVisitor<Headers> extractor =
        (ContextVisitor<Headers>)
            accessClass
                .getClassLoader()
                .loadClass(TextMapExtractAdapter.class.getName())
                .getConstructor(boolean.class)
                .newInstance(false);
    for (int i = 0; i < 3; i++) {
      assertNull(get.invoke(null));
      assertFalse((boolean) needsInitialization.invoke(null));
      // A disabled helper must return before inspecting the lookup or binding any targets.
      initialize.invoke(null, (Object) null);

      byte[] value = {'a'};
      RecordHeader header =
          new RecordHeader(ByteBuffer.wrap("baggage".getBytes(UTF_8)), ByteBuffer.wrap(value));
      Map<String, String> seen = new LinkedHashMap<>();
      extractor.forEachKey(
          new RecordHeaders().add(header),
          (key, decoded) -> {
            seen.put(key, decoded);
            return true;
          });
      assertEquals(singletonMap("baggage", "a"), seen);
      value[0] = 'b';
      assertEquals("a", new String(header.value(), UTF_8));
    }
    assertEquals(attempts + 1, FailingSetup.attempts);
  }

  private static AsmVisitorWrapper failSetup(boolean failConstruction) throws Exception {
    if (failConstruction) {
      return MemberSubstitution.strict()
          .constructor(isDeclaredBy(MutableCallSite.class))
          .replaceWith(FailingSetup.class.getMethod("newCallSite", MethodType.class))
          .on(named("getterCallSite"));
    }
    return MemberSubstitution.strict()
        .method(isDeclaredBy(MutableCallSite.class).and(named("dynamicInvoker")))
        .replaceWith(FailingSetup.class.getMethod("dynamicInvoker", MutableCallSite.class))
        .on(isTypeInitializer());
  }

  /** Public so the isolated helper can call these failure injections. */
  public static final class FailingSetup {
    private static int attempts;

    public static MutableCallSite newCallSite(MethodType type) {
      attempts++;
      throw new LinkageError("Injected call-site construction failure");
    }

    public static MethodHandle dynamicInvoker(MutableCallSite callSite) {
      attempts++;
      throw new LinkageError("Injected dynamic-invoker failure");
    }
  }
}
