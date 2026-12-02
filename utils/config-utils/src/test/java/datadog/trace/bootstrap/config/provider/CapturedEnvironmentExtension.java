package datadog.trace.bootstrap.config.provider;

import datadog.trace.api.env.CapturedEnvironment;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.ExtensionContext.Namespace;

/** Restores the properties of the captured environment, which tests change, after each test. */
final class CapturedEnvironmentExtension implements BeforeEachCallback, AfterEachCallback {
  private static final Namespace NAMESPACE = Namespace.create(CapturedEnvironmentExtension.class);
  private static final String SAVED_PROPERTIES = "savedProperties";

  @Override
  public void beforeEach(ExtensionContext context) {
    context
        .getStore(NAMESPACE)
        .put(SAVED_PROPERTIES, new HashMap<>(CapturedEnvironment.get().getProperties()));
  }

  @Override
  @SuppressWarnings("unchecked")
  public void afterEach(ExtensionContext context) {
    Map<String, String> saved = context.getStore(NAMESPACE).get(SAVED_PROPERTIES, Map.class);
    Map<String, String> properties = CapturedEnvironment.get().getProperties();
    properties.clear();
    properties.putAll(saved);
  }
}
