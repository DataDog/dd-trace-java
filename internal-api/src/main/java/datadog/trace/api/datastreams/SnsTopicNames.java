package datadog.trace.api.datastreams;

/** Derives the topic name that DSM and span tags use for an SNS publish target. */
public final class SnsTopicNames {
  private static final String PLATFORM_ENDPOINT_PREFIX = "endpoint/";

  private SnsTopicNames() {}

  /**
   * Returns the topic name of an SNS publish target ARN, or null when no name can be derived.
   *
   * <p>A topic ARN maps to the topic name. A mobile platform endpoint ARN ({@code
   * arn:aws:sns:region:account:endpoint/platform/application/id}) maps to the platform application
   * name: the endpoint id is per device, and using it would make every device its own topic.
   */
  public static String fromArn(String arn) {
    if (arn == null) {
      return null;
    }
    String resource = arn.substring(arn.lastIndexOf(':') + 1);
    if (!resource.startsWith(PLATFORM_ENDPOINT_PREFIX)) {
      return resource.isEmpty() ? null : resource;
    }
    int applicationStart = resource.indexOf('/', PLATFORM_ENDPOINT_PREFIX.length()) + 1;
    int applicationEnd = resource.indexOf('/', applicationStart);
    return applicationStart > 0 && applicationEnd > applicationStart
        ? resource.substring(applicationStart, applicationEnd)
        : null;
  }
}
