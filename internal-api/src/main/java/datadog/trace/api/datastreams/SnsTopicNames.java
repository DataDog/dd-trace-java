package datadog.trace.api.datastreams;

/**
 * Derives the DSM topic name of an SNS publish target.
 */
public final class SnsTopicNames {
  private static final String PLATFORM_ENDPOINT_PREFIX = "endpoint/";

  private SnsTopicNames() {
  }

  /**
   * Returns the DSM topic name of an SNS publish target ARN, or null when no name can be derived.
   * The ARN's last segment is mapped as in {@link #fromTopicName}.
   */
  public static String fromArn(String arn) {
    return arn == null ? null : fromTopicName(arn.substring(arn.lastIndexOf(':') + 1));
  }

  /**
   * Returns the DSM topic name for the last segment of an SNS publish target ARN, or null when no
   * name can be derived.
   *
   * <p>A topic name stays as it is. A mobile platform endpoint ({@code
   * endpoint/platform/application/id}) maps to the platform application name: the endpoint id is
   * per device, and using it would make every device its own topic.
   */
  public static String fromTopicName(String topicName) {
    if (topicName == null) {
      return null;
    }
    if (!topicName.startsWith(PLATFORM_ENDPOINT_PREFIX)) {
      return topicName.isEmpty() ? null : topicName;
    }
    int applicationStart = topicName.indexOf('/', PLATFORM_ENDPOINT_PREFIX.length()) + 1;
    int applicationEnd = topicName.indexOf('/', applicationStart);
    return applicationStart > 0 && applicationEnd > applicationStart
        ? topicName.substring(applicationStart, applicationEnd)
        : null;
  }
}
