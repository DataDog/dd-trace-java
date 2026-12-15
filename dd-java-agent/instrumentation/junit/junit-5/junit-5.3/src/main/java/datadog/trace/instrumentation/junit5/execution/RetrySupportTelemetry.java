package datadog.trace.instrumentation.junit5.execution;

import datadog.environment.JavaVirtualMachine;
import datadog.trace.api.telemetry.LogCollector;
import datadog.trace.instrumentation.junit5.JUnitPlatformUtils;
import datadog.trace.instrumentation.junit5.TestEventsHandlerHolder;
import java.util.Locale;
import javax.annotation.Nullable;
import org.junit.platform.engine.TestDescriptor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Reports unsupported JUnit 5 retry environments (e.g. legacy JUnit 5 on a JVM denying final-field
 * mutation under JEP 500) once per engine per session via tracer telemetry logs.
 */
public final class RetrySupportTelemetry {

  private static final Logger LOGGER = LoggerFactory.getLogger(RetrySupportTelemetry.class);
  private static final String UNKNOWN = "unknown";
  private static final int MAX_TAG_VALUE_LENGTH = 64;

  private RetrySupportTelemetry() {}

  public static void reportUnsupportedRetries(
      @Nullable String engineId, boolean descriptorRetriesSupported, boolean taskRetriesSupported) {
    String normalizedEngineId = nonEmptyOrUnknown(engineId);
    if (!TestEventsHandlerHolder.markUnsupportedRetriesReported(normalizedEngineId)) {
      return;
    }

    String frameworkName = JUnitPlatformUtils.getFrameworkName(engineId);
    String frameworkVersion = nonEmptyOrUnknown(TestEventsHandlerHolder.getEngineVersion(engineId));
    String platformVersion = nonEmptyOrUnknown(getPlatformVersion());
    String runtimeVersion = nonEmptyOrUnknown(JavaVirtualMachine.getRuntimeVersion());
    String runtimeVendor = nonEmptyOrUnknown(JavaVirtualMachine.getRuntimeVendor());
    String runtimePatches = JavaVirtualMachine.getRuntimePatches();
    String reason = unsupportedReason(descriptorRetriesSupported, taskRetriesSupported);

    StringBuilder messageBuilder = new StringBuilder(192);
    messageBuilder
        .append("Test retries are not supported for framework ")
        .append(frameworkName)
        .append(" (version=")
        .append(frameworkVersion)
        .append(", engine=")
        .append(normalizedEngineId)
        .append(", junit_platform_version=")
        .append(platformVersion)
        .append(") on JVM ")
        .append(runtimeVersion);
    if (runtimePatches != null && !runtimePatches.isEmpty()) {
      messageBuilder.append('+').append(runtimePatches);
    }
    messageBuilder
        .append(" (")
        .append(runtimeVendor)
        .append("): ")
        .append(reason)
        .append(". Continuing without retries; upgrade JUnit 5 to 5.13+ to re-enable retries.");
    String message = messageBuilder.toString();

    String tags =
        "ci_visibility:true"
            + ",test_framework:"
            + sanitizeTagValue(frameworkName)
            + ",test_framework_version:"
            + sanitizeTagValue(frameworkVersion)
            + ",test_engine:"
            + sanitizeTagValue(normalizedEngineId)
            + ",junit_platform_version:"
            + sanitizeTagValue(platformVersion)
            + ",retry_unsupported_reason:"
            + reason;

    // Exclude SLF4J forwarding so DDTelemetryLogger does not send a second unformatted entry.
    LOGGER.warn(LogCollector.EXCLUDE_TELEMETRY, "{}", message);
    LogCollector.get().addLogMessage("WARN", message, null, tags);
  }

  private static String unsupportedReason(
      boolean descriptorRetriesSupported, boolean taskRetriesSupported) {
    if (!descriptorRetriesSupported && !taskRetriesSupported) {
      return "descriptor_and_task_unsupported";
    }
    if (!descriptorRetriesSupported) {
      return "descriptor_copy_unsupported";
    }
    return "task_creation_unsupported";
  }

  @Nullable
  private static String getPlatformVersion() {
    Package pkg = TestDescriptor.class.getPackage();
    return pkg != null ? pkg.getImplementationVersion() : null;
  }

  private static String nonEmptyOrUnknown(@Nullable String value) {
    return value != null && !value.isEmpty() ? value : UNKNOWN;
  }

  static String sanitizeTagValue(@Nullable String value) {
    if (value == null || value.isEmpty()) {
      return UNKNOWN;
    }
    String lower = value.toLowerCase(Locale.ROOT);
    int len = Math.min(lower.length(), MAX_TAG_VALUE_LENGTH);
    StringBuilder sb = new StringBuilder(len);
    for (int i = 0; i < len; i++) {
      char c = lower.charAt(i);
      if ((c >= 'a' && c <= 'z')
          || (c >= '0' && c <= '9')
          || c == '.'
          || c == '_'
          || c == '-'
          || c == '/') {
        sb.append(c);
      } else {
        sb.append('_');
      }
    }
    return sb.length() == 0 ? UNKNOWN : sb.toString();
  }
}
