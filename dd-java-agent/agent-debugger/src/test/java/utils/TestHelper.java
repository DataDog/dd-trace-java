package utils;

import static java.util.Collections.emptySet;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

import datadog.trace.api.Config;
import datadog.trace.api.debugger.CodeOriginConfig;
import datadog.trace.api.debugger.DistributedDebuggerConfig;
import datadog.trace.api.debugger.DynamicInstrumentationConfig;
import datadog.trace.api.debugger.ExceptionReplayConfig;
import datadog.trace.api.debugger.SymbolDatabaseConfig;
import datadog.trace.api.debugger.ThirdPartyLibrariesConfig;
import datadog.trace.api.dogstatsd.DogStatsDConfig;
import datadog.trace.api.stats.TraceStatsConfig;
import datadog.trace.api.writer.WriterConfig;
import java.io.IOException;
import java.lang.reflect.Field;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.List;
import java.util.Properties;
import java.util.function.BooleanSupplier;

public class TestHelper {
  private static final Properties CONFIG_OVERRIDES = new Properties();
  private static final String[] CONFIG_GROUP_FIELDS = {
    "dynamicInstrumentation",
    "symbolDatabase",
    "exceptionReplay",
    "codeOrigin",
    "distributedDebugger",
    "thirdPartyLibraries"
  };

  public static String getFixtureContent(String fixture) throws IOException, URISyntaxException {
    return new String(Files.readAllBytes(Paths.get(TestHelper.class.getResource(fixture).toURI())));
  }

  public static List<String> getFixtureLines(String fixture) {
    try {
      return Files.readAllLines(Paths.get(TestHelper.class.getResource(fixture).toURI()));
    } catch (Exception e) {
      throw new RuntimeException(e.getMessage(), e);
    }
  }

  public static void setFieldInConfig(Object target, String fieldName, Object value) {
    try {
      Field field = target.getClass().getDeclaredField(fieldName);
      field.setAccessible(true);
      field.set(target, value); // TODO: JEP 500 - avoid mutating final fields
    } catch (Throwable e) {
      e.printStackTrace();
    }
  }

  /**
   * Creates a mock config whose config groups are mocks too, so tests stub the group settings.
   *
   * @return the mock config
   */
  public static Config mockConfig() {
    Config config = mock(Config.class);
    DynamicInstrumentationConfig dynamicInstrumentation = mock(DynamicInstrumentationConfig.class);
    lenient().when(dynamicInstrumentation.redactedIdentifiers()).thenReturn("");
    lenient().when(dynamicInstrumentation.redactedTypes()).thenReturn("");
    lenient().when(config.getDynamicInstrumentationConfig()).thenReturn(dynamicInstrumentation);
    lenient().when(config.getSymbolDatabaseConfig()).thenReturn(mock(SymbolDatabaseConfig.class));
    lenient().when(config.getExceptionReplayConfig()).thenReturn(mock(ExceptionReplayConfig.class));
    lenient().when(config.getCodeOriginConfig()).thenReturn(mock(CodeOriginConfig.class));
    lenient()
        .when(config.getDistributedDebuggerConfig())
        .thenReturn(mock(DistributedDebuggerConfig.class));
    ThirdPartyLibrariesConfig thirdPartyLibraries = mock(ThirdPartyLibrariesConfig.class);
    lenient().when(thirdPartyLibraries.includes()).thenReturn(emptySet());
    lenient().when(thirdPartyLibraries.excludes()).thenReturn(emptySet());
    lenient().when(thirdPartyLibraries.shadingIdentifiers()).thenReturn(emptySet());
    lenient().when(config.getThirdPartyLibrariesConfig()).thenReturn(thirdPartyLibraries);
    lenient().when(config.getDogStatsDConfig()).thenReturn(mock(DogStatsDConfig.class));
    lenient().when(config.getTraceStatsConfig()).thenReturn(mock(TraceStatsConfig.class));
    lenient().when(config.getWriterConfig()).thenReturn(mock(WriterConfig.class));
    return config;
  }

  /**
   * Overrides a setting of the config groups of the global config, on top of the previous
   * overrides. The groups are replaced, not mutated, so threads reading them see either version.
   *
   * @param key the setting key, in system property form without the {@code dd.} prefix
   * @param value the value
   */
  public static synchronized void overrideConfig(String key, String value) {
    CONFIG_OVERRIDES.setProperty(key, value);
    Config overridden = Config.get(CONFIG_OVERRIDES);
    for (String group : CONFIG_GROUP_FIELDS) {
      try {
        Field field = Config.class.getDeclaredField(group);
        field.setAccessible(true);
        field.set(
            Config.get(), field.get(overridden)); // TODO: JEP 500 - avoid mutating final fields
      } catch (ReflectiveOperationException e) {
        throw new IllegalStateException(e);
      }
    }
  }

  public static void assertWithTimeout(BooleanSupplier predicate, Duration timeout) {
    Duration sleepTime = Duration.ofMillis(10);
    long count = timeout.toMillis() / sleepTime.toMillis();
    while (count-- > 0 && !predicate.getAsBoolean()) {
      try {
        Thread.sleep(sleepTime.toMillis());
      } catch (InterruptedException e) {
        throw new RuntimeException(e);
      }
    }
    assertTrue(predicate.getAsBoolean());
  }
}
