package datadog.trace.civisibility.source.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import datadog.trace.api.Config;
import datadog.trace.api.civisibility.CiVisibilityCoverageConfig;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

class PackageTreeTest {

  @Test
  void warnsWhenRootPackagesExceedTheLimit() {
    assertEquals(1, warningsFor(config(Collections.emptyList()), "a", "b", "c"));
  }

  @Test
  void doesNotWarnWithinTheLimit() {
    assertEquals(0, warningsFor(config(Collections.emptyList()), "a/b", "a/c", "d"));
  }

  @Test
  void doesNotWarnWhenIncludesAreConfigured() {
    assertEquals(0, warningsFor(config(Collections.singletonList("a.*")), "a", "b", "c"));
  }

  private static Config config(List<String> coverageIncludes) {
    Config config = mock(Config.class);
    CiVisibilityCoverageConfig coverage = mock(CiVisibilityCoverageConfig.class);
    when(coverage.rootPackagesLimit()).thenReturn(2);
    when(coverage.enabled()).thenReturn(true);
    when(coverage.includes()).thenReturn(coverageIncludes);
    when(config.getCiVisibilityCoverageConfig()).thenReturn(coverage);
    return config;
  }

  private static long warningsFor(Config config, String... packages) {
    Logger logger = (Logger) LoggerFactory.getLogger(PackageTree.class);
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    logger.addAppender(appender);
    try {
      PackageTree tree = new PackageTree(config);
      for (String packagePath : packages) {
        tree.add(Paths.get(packagePath));
      }
      tree.asList();
      return appender.list.stream().filter(event -> event.getLevel() == Level.WARN).count();
    } finally {
      logger.detachAppender(appender);
    }
  }
}
