package datadog.trace.bootstrap;

import static datadog.trace.bootstrap.ClassDefiner.defineOrNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import datadog.instrument.classinject.ClassInjector;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class ClassDefinerTest {
  private static final String FIXTURE = Fixture.class.getName();

  /** Defined into fresh class loaders; it only depends on {@code Object}. */
  public static final class Fixture {}

  @BeforeAll
  static void enableInjection() {
    ClassInjector.enableClassInjection(ByteBuddyAgent.install());
  }

  @Test
  void definesIntoTheDomainsLoader() throws IOException {
    ProtectionDomain domain = freshDomain();
    long defined = ClassDefiner.defined();

    Class<?> fixture = defineOrNull(FIXTURE, fixtureBytes(), domain);

    assertNotNull(fixture);
    assertEquals(FIXTURE, fixture.getName());
    assertSame(domain.getClassLoader(), fixture.getClassLoader());
    assertEquals(defined + 1, ClassDefiner.defined());
  }

  @Test
  void aSecondDefinitionReturnsTheFirstClass() throws IOException {
    ProtectionDomain domain = freshDomain();
    Class<?> first = defineOrNull(FIXTURE, fixtureBytes(), domain);

    assertSame(first, defineOrNull(FIXTURE, fixtureBytes(), domain));
  }

  @Test
  void racingDefinitionsAllGetTheSameClass() throws Exception {
    ProtectionDomain domain = freshDomain();
    byte[] bytes = fixtureBytes();
    int threads = 16;
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      List<Future<Class<?>>> results = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        results.add(
            pool.submit(() -> {
              start.await();
              return defineOrNull(FIXTURE, bytes, domain);
            }));
      }
      start.countDown();
      Class<?> winner = results.get(0).get();
      assertNotNull(winner);
      for (Future<Class<?>> result : results) {
        assertSame(winner, result.get());
      }
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void aFailureIsDeclinedAndNotRemembered() throws IOException {
    ProtectionDomain domain = freshDomain();
    byte[] corrupt = fixtureBytes();
    corrupt[0] = 0; // no longer a class file
    long declined = ClassDefiner.declined();

    assertNull(defineOrNull(FIXTURE, corrupt, domain));
    assertEquals(declined + 1, ClassDefiner.declined());

    // the same name can still be defined later
    assertNotNull(defineOrNull(FIXTURE, fixtureBytes(), domain));
  }

  @Test
  void theBootstrapLoaderIsDeclined() throws IOException {
    long declined = ClassDefiner.declined();

    assertNull(defineOrNull(FIXTURE, fixtureBytes(), new ProtectionDomain(null, null)));
    assertEquals(declined + 1, ClassDefiner.declined());
  }

  private static ProtectionDomain freshDomain() {
    ClassLoader loader = new ClassLoader(null) {};
    return new ProtectionDomain(null, null, loader, null);
  }

  private static byte[] fixtureBytes() throws IOException {
    String resource = FIXTURE.replace('.', '/') + ".class";
    try (InputStream in = ClassDefinerTest.class.getClassLoader().getResourceAsStream(resource)) {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buffer = new byte[4096];
      for (int n; (n = in.read(buffer)) > 0; ) {
        out.write(buffer, 0, n);
      }
      return Arrays.copyOf(out.toByteArray(), out.size());
    }
  }
}
