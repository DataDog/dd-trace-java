package datadog.trace.api.iast;

/** Exposes the package-private test hooks of {@link InstrumentationBridge} to other packages. */
public final class InstrumentationBridgeTestHelper {

  private InstrumentationBridgeTestHelper() {}

  /** Unregisters every IAST module from {@link InstrumentationBridge}. */
  public static void clearIastModules() {
    InstrumentationBridge.clearIastModules();
  }
}
