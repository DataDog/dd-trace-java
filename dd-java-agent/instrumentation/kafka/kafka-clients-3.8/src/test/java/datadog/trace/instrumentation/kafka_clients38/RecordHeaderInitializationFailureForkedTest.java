package datadog.trace.instrumentation.kafka_clients38;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Collections.singletonMap;
import static net.bytebuddy.matcher.ElementMatchers.isDeclaredBy;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import datadog.trace.bootstrap.instrumentation.api.AgentPropagation.ContextVisitor;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.LinkedHashMap;
import java.util.Map;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.asm.MemberSubstitution;
import net.bytebuddy.dynamic.loading.ClassLoadingStrategy;
import org.apache.kafka.common.header.Headers;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.tabletest.junit.TableTest;

public class RecordHeaderInitializationFailureForkedTest {
  @TableTest({
    "scenario                   | field      ",
    "decoded key getter fails   | key        ",
    "key buffer getter fails    | keyBuffer  ",
    "decoded value getter fails | value      ",
    "value buffer getter fails  | valueBuffer"
  })
  void usesKafkaAccessorsAfterGetterLinkageFails(String field) throws Exception {
    FailingSetup.field = field;
    int failures = FailingSetup.failures;
    Class<?> accessClass =
        new ByteBuddy()
            .redefine(RecordHeaderAccess.class)
            .visit(
                MemberSubstitution.strict()
                    .method(isDeclaredBy(MethodHandles.Lookup.class).and(named("findGetter")))
                    .replaceWith(
                        FailingSetup.class.getMethod(
                            "findGetter",
                            MethodHandles.Lookup.class,
                            Class.class,
                            String.class,
                            Class.class))
                    .on(named("getter")))
            .make()
            .include(new ByteBuddy().redefine(TextMapExtractAdapter.class).make())
            .load(getClass().getClassLoader(), ClassLoadingStrategy.Default.CHILD_FIRST)
            .getLoaded();
    Method get = accessClass.getDeclaredMethod("get");
    get.setAccessible(true);

    @SuppressWarnings("unchecked")
    ContextVisitor<Headers> extractor =
        (ContextVisitor<Headers>)
            accessClass
                .getClassLoader()
                .loadClass(TextMapExtractAdapter.class.getName())
                .getConstructor(boolean.class)
                .newInstance(false);
    for (int i = 0; i < 3; i++) {
      // The helper stays usable even after a partial initialization failure.
      assertNull(get.invoke(null));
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
    assertEquals(failures + 1, FailingSetup.failures);
  }

  /** Public so the isolated helper can call this failure injection. */
  public static final class FailingSetup {
    private static String field;
    private static int failures;

    public static MethodHandle findGetter(
        MethodHandles.Lookup lookup, Class<?> owner, String name, Class<?> type)
        throws ReflectiveOperationException {
      if (name.equals(field)) {
        failures++;
        throw new LinkageError("Injected getter linkage failure");
      }
      return lookup.findGetter(owner, name, type);
    }
  }
}
