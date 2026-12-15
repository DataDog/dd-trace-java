package datadog.trace.instrumentation.junit5.execution;

import datadog.trace.api.telemetry.LogCollector;
import datadog.trace.instrumentation.junit5.JUnitPlatformUtils;
import datadog.trace.instrumentation.junit5.TestEventsHandlerHolder;
import java.util.Locale;
import java.util.regex.Pattern;
import javax.annotation.Nullable;
import org.junit.platform.engine.TestDescriptor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Reports unsupported JUnit 5 retry environments once per engine per session via tracer telemetry
 * logs (JVM runtime metadata is attached automatically on the telemetry envelope).
 */
public final class RetrySupportTelemetry {

  private static final Logger LOGGER = LoggerFactory.getLogger(RetrySupportTelemetry.class);
  private static final String UNKNOWN = "unknown";
  private static final Pattern INVALID_TAG_CHARS = Pattern.compile("[^a-z0-9._/-]");

  private RetrySupportTelemetry() {}

  public static void reportUnsupportedRetries(
      @Nullable String engineId, boolean descriptorSupported, boolean taskSupported) {
    String engine = nonEmptyOrUnknown(engineId);
    if (!TestEventsHandlerHolder.markUnsupportedRetriesReported(engine)) {
      return;
    }

    String framework = JUnitPlatformUtils.getFrameworkName(engineId);
    String frameworkVersion = nonEmptyOrUnknown(TestEventsHandlerHolder.getEngineVersion(engineId));
    Package pkg = TestDescriptor.class.getPackage();
    String platformVersion = nonEmptyOrUnknown(pkg != null ? pkg.getImplementationVersion() : null);
    String reason =
        !descriptorSupported && !taskSupported
            ? "descriptor_and_task_unsupported"
            : !descriptorSupported ? "descriptor_copy_unsupported" : "task_creation_unsupported";

    String message =
        "Test retries are not supported for "
            + framework
            + " (version="
            + frameworkVersion
            + ", engine="
            + engine
            + ", junit_platform="
            + platformVersion
            + "): "
            + reason
            + ". Continuing without retries; upgrade JUnit 5 to 5.13+ to re-enable retries.";

    String tags =
        "ci_visibility:true,test_framework:"
            + sanitizeTag(framework)
            + ",test_framework_version:"
            + sanitizeTag(frameworkVersion)
            + ",test_engine:"
            + sanitizeTag(engine)
            + ",junit_platform_version:"
            + sanitizeTag(platformVersion)
            + ",retry_unsupported_reason:"
            + reason;

    // Exclude SLF4J forwarding so DDTelemetryLogger does not send a second unformatted entry.
    LOGGER.warn(LogCollector.EXCLUDE_TELEMETRY, "{}", message);
    LogCollector.get().addLogMessage("WARN", message, null, tags);
  }

  private static String nonEmptyOrUnknown(@Nullable String value) {
    return value != null && !value.isEmpty() ? value : UNKNOWN;
  }

  private static String sanitizeTag(String value) {
    String lower = value.toLowerCase(Locale.ROOT);
    if (lower.length() > 64) {
      lower = lower.substring(0, 64);
    }
    return INVALID_TAG_CHARS.matcher(lower).replaceAll("_");
  }
}
