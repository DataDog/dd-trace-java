package datadog.trace.core.scopemanager;

import static datadog.trace.api.config.TracerConfig.SCOPE_DEPTH_LIMIT;
import static org.junit.jupiter.api.Assertions.assertSame;

import datadog.context.Context;
import datadog.context.ContextKey;
import datadog.context.ContextScope;
import datadog.trace.api.Config;
import java.util.Properties;
import org.junit.jupiter.api.Test;

/** Exercises default selection before explicit installation, without enabling test replacement. */
class ContextManagerDefaultInstallationForkedTest {
  @Test
  void firstLegacyLookupSelectsTheManagerForSubsequentInstallation() {
    ContinuableScopeManager selected = ContextManagerInstaller.legacyScopeManager();
    Properties properties = new Properties();
    properties.setProperty(SCOPE_DEPTH_LIMIT, "1");

    ContextManagerInstaller.install(Config.get(properties));
    ContextManagerInstaller.install();

    assertSame(selected, ContextManagerInstaller.legacyScopeManager());
    Context first = Context.root().with(ContextKey.named("first"), "value");
    Context second = first.with(ContextKey.named("second"), "value");
    try (ContextScope ignored = first.attach();
        ContextScope nested = second.attach()) {
      // The later depth limit of one must not replace the default manager's configuration.
      assertSame(second, Context.current());
    }
    assertSame(Context.root(), Context.current());
  }
}
