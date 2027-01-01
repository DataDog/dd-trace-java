package datadog.trace.api.iast;

import java.util.Set;

/**
 * Exposes the package-private test hooks of {@link InstrumentationBridge} to other packages.
 */
public final class InstrumentationBridgeTestHelper {
  private InstrumentationBridgeTestHelper() {
  }

  /**
   * Unregisters every IAST module from {@link InstrumentationBridge}.
   */
  public static void clearIastModules() {
    InstrumentationBridge.clearIastModules();
  }

  /**
   * Returns the registered module for {@code type}, or {@code null} when none is registered.
   */
  public static <M extends IastModule> M getIastModule(Class<M> type) {
    return InstrumentationBridge.getIastModule(type);
  }

  /**
   * Returns every IAST module type known to {@link InstrumentationBridge}.
   */
  public static Set<Class<? extends IastModule>> getIastModules() {
    return InstrumentationBridge.getIastModules();
  }
}
