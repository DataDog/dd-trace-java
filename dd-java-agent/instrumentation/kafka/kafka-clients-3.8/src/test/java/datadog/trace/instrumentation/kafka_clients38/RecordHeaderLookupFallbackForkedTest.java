package datadog.trace.instrumentation.kafka_clients38;

import static datadog.instrument.classinject.ClassInjector.enableClassInjection;
import static datadog.instrument.classinject.ClassInjector.injectClasses;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Collections.singletonMap;
import static net.bytebuddy.agent.ByteBuddyAgent.install;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;

import datadog.trace.bootstrap.instrumentation.api.AgentPropagation.ContextVisitor;
import java.io.IOException;
import java.lang.module.Configuration;
import java.lang.module.ModuleDescriptor;
import java.lang.module.ModuleFinder;
import java.lang.module.ModuleReader;
import java.lang.module.ModuleReference;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import net.bytebuddy.dynamic.ClassFileLocator;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.junit.jupiter.api.BeforeAll;
import org.slf4j.LoggerFactory;
import org.tabletest.junit.TableTest;

class RecordHeaderLookupFallbackForkedTest {
  @BeforeAll
  static void enableHelperInjection() {
    enableClassInjection(install());
  }

  // Reuse the real Kafka classes with different descriptors to exercise JPMS access checks.
  // The published Kafka jars are automatic modules; the closed descriptor models repackaging.
  @TableTest({
    "Scenario              | Kind      | Available",
    "automatic module      | automatic | true     ",
    "open named module     | open      | true     ",
    "opened header package | opened    | true     ",
    "closed named module   | closed    | false    "
  })
  void usesKafkaAccessorsWhenModuleDoesNotOpenHeaders(String kind, boolean available)
      throws Exception {
    ModuleReference kafkaJar =
        ModuleFinder.of(
                Paths.get(
                    RecordHeader.class.getProtectionDomain().getCodeSource().getLocation().toURI()))
            .findAll()
            .iterator()
            .next();
    String name = "kafka.clients";
    ModuleDescriptor.Builder descriptor;
    if (kind.equals("automatic")) {
      descriptor = ModuleDescriptor.newAutomaticModule(name);
    } else {
      descriptor =
          kind.equals("open")
              ? ModuleDescriptor.newOpenModule(name)
              : ModuleDescriptor.newModule(name);
      descriptor.exports("org.apache.kafka.common.header");
      descriptor.exports("org.apache.kafka.common.header.internals");
      if (kind.equals("opened")) {
        descriptor.opens("org.apache.kafka.common.header.internals");
      }
    }
    ModuleReference reference =
        new ModuleReference(
            descriptor.packages(kafkaJar.descriptor().packages()).build(),
            kafkaJar.location().orElseThrow()) {
          @Override
          public ModuleReader open() throws IOException {
            return kafkaJar.open();
          }
        };
    ModuleFinder finder =
        new ModuleFinder() {
          @Override
          public Optional<ModuleReference> find(String moduleName) {
            return name.equals(moduleName) ? Optional.of(reference) : Optional.empty();
          }

          @Override
          public Set<ModuleReference> findAll() {
            return Set.of(reference);
          }
        };
    Configuration configuration =
        ModuleLayer.boot().configuration().resolve(finder, ModuleFinder.of(), Set.of(name));
    ModuleLayer.Controller controller =
        ModuleLayer.defineModulesWithOneLoader(
            configuration, List.of(ModuleLayer.boot()), getClass().getClassLoader());
    ClassLoader loader = controller.layer().findLoader(name);
    Module kafka = controller.layer().findModule(name).orElseThrow();
    // HelperInjector adds reads to the helper module, without opening Kafka's packages.
    controller.addReads(kafka, loader.getUnnamedModule());
    controller.addReads(kafka, LoggerFactory.class.getModule());
    Map<String, byte[]> helpers = new LinkedHashMap<>();
    try (ClassFileLocator locator =
        ClassFileLocator.ForClassLoader.of(getClass().getClassLoader())) {
      for (Class<?> helper :
          new Class<?>[] {RecordHeaderAccess.class, TextMapExtractAdapter.class}) {
        helpers.put(helper.getName(), locator.locate(helper.getName()).resolve());
      }
    }
    injectClasses(helpers, loader);
    Class<?> access = loader.loadClass(RecordHeaderAccess.class.getName());
    Class<?> headerClass = loader.loadClass(RecordHeader.class.getName());
    assertSame(loader, headerClass.getClassLoader());
    assertSame(loader, access.getClassLoader());
    assertSame(kafka, headerClass.getModule());
    assertFalse(access.getModule().isNamed());
    assertEquals(
        available, kafka.isOpen("org.apache.kafka.common.header.internals", access.getModule()));
    Method get = access.getDeclaredMethod("get");
    get.setAccessible(true);
    assertEquals(available, get.invoke(null) != null);
    @SuppressWarnings("unchecked")
    ContextVisitor<Object> extractor =
        (ContextVisitor<Object>)
            loader
                .loadClass(TextMapExtractAdapter.class.getName())
                .getConstructor(boolean.class)
                .newInstance(false);
    Class<?> headersClass =
        loader.loadClass("org.apache.kafka.common.header.internals.RecordHeaders");
    Method add =
        headersClass.getMethod("add", loader.loadClass("org.apache.kafka.common.header.Header"));
    for (int i = 0; i < 3; i++) {
      byte[] value = {'a'};
      Object header =
          headerClass
              .getConstructor(ByteBuffer.class, ByteBuffer.class)
              .newInstance(ByteBuffer.wrap("baggage".getBytes(UTF_8)), ByteBuffer.wrap(value));
      Object headers = headersClass.getConstructor().newInstance();
      add.invoke(headers, header);
      Map<String, String> seen = new LinkedHashMap<>();
      extractor.forEachKey(
          headers,
          (key, decoded) -> {
            seen.put(key, decoded);
            return true;
          });
      assertEquals(singletonMap("baggage", "a"), seen);
      value[0] = 'b';
      // Closed modules copy through Kafka's accessors; supported modules retain the live buffer.
      assertEquals(
          available ? "b" : "a",
          new String((byte[]) headerClass.getMethod("value").invoke(header), UTF_8));
    }
  }
}
