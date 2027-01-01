package datadog.trace.instrumentation.googlepubsub;

import static datadog.trace.api.datastreams.DataStreamsTags.Direction.INBOUND;
import static datadog.trace.api.datastreams.DataStreamsTags.createWithSubscription;
import static datadog.trace.bootstrap.instrumentation.api.AgentPropagation.extractContextAndGetSpanContext;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import com.google.protobuf.Timestamp;
import com.google.pubsub.v1.PubsubMessage;
import datadog.trace.api.Config;
import datadog.trace.api.Functions;
import datadog.trace.api.cache.DDCache;
import datadog.trace.api.cache.DDCaches;
import datadog.trace.api.datastreams.DataStreamsContext;
import datadog.trace.api.datastreams.DataStreamsTags;
import datadog.trace.api.naming.SpanNaming;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentSpanContext;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.bootstrap.instrumentation.api.InstrumentationTags;
import datadog.trace.bootstrap.instrumentation.api.InternalSpanTypes;
import datadog.trace.bootstrap.instrumentation.api.Tags;
import datadog.trace.bootstrap.instrumentation.api.UTF8BytesString;
import datadog.trace.bootstrap.instrumentation.decorator.MessagingClientDecorator;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class PubSubDecorator extends MessagingClientDecorator {
  private static class RegexExtractor implements Function<CharSequence, CharSequence> {
    private final Pattern pattern;
    private final int group;

    public RegexExtractor(final String regex, final int group) {
      pattern = Pattern.compile(regex);
      this.group = group;
    }

    @Override
    public CharSequence apply(CharSequence input) {
      final Matcher matcher = pattern.matcher(input);
      if (matcher.matches() && group <= matcher.groupCount()) {
        return matcher.group(group);
      }
      return input;
    }
  }

  private static final String PUBSUB = "google-pubsub";
  public static final CharSequence JAVA_PUBSUB = UTF8BytesString.create("java-google-pubsub");
  public static final CharSequence PUBSUB_CONSUME = UTF8BytesString.create(SpanNaming
    .instance()
    .namingSchema()
    .messaging()
    .inboundOperation(PUBSUB)
  );
  public static final CharSequence PUBSUB_PRODUCE = UTF8BytesString.create(SpanNaming
    .instance()
    .namingSchema()
    .messaging()
    .outboundOperation(PUBSUB)
  );
  private static final DDCache<CharSequence, CharSequence> TOPIC_NAME_CACHE =
      DDCaches.newFixedSizeCache(32);
  private static final DDCache<CharSequence, CharSequence> SUBSCRIPTION_NAME_CACHE =
      DDCaches.newFixedSizeCache(32);
  private static final DDCache<CharSequence, CharSequence> PRODUCER_RESOURCE_NAME_CACHE =
      DDCaches.newFixedSizeCache(32);
  private static final DDCache<CharSequence, CharSequence> CONSUMER_RESOURCE_NAME_CACHE =
      DDCaches.newFixedSizeCache(32);
  private static final Functions.Prefix PRODUCER_PREFIX = new Functions.Prefix("Produce Topic ");
  private static final Functions.Prefix CONSUMER_PREFIX =
      new Functions.Prefix("Consume Subscription ");
  private static final Function<CharSequence, CharSequence> TOPIC_EXTRACTION_FUNCTION =
      new RegexExtractor("^projects/(.+)/topics/(.+)$", 2).andThen(UTF8BytesString::create);
  private static final Function<CharSequence, CharSequence> SUBSCRIPTION_EXTRACTION_FUNCTION =
      new RegexExtractor("^projects/(.+)/subscriptions/(.+)$", 2).andThen(UTF8BytesString::create);
  // Full resource paths; project, topic and subscription IDs never contain '/'.
  private static final Pattern FULL_TOPIC_PATH = Pattern.compile("^projects/[^/]+/topics/[^/]+$");
  private static final Pattern FULL_SUBSCRIPTION_PATH =
      Pattern.compile("^projects/[^/]+/subscriptions/[^/]+$");
  private static final DDCache<String, String> TOPIC_PATH_CACHE = DDCaches.newFixedSizeCache(32);
  private static final DDCache<String, String> SUBSCRIPTION_PATH_CACHE =
      DDCaches.newFixedSizeCache(32);
  public static final PubSubDecorator PRODUCER_DECORATE = new PubSubDecorator(
      Tags.SPAN_KIND_PRODUCER,
      InternalSpanTypes.MESSAGE_PRODUCER,
      SpanNaming
        .instance()
        .namingSchema()
        .messaging()
        .outboundService(PUBSUB, Config.get().isGooglePubSubLegacyTracingEnabled())
  );
  public static final PubSubDecorator CONSUMER_DECORATE = new PubSubDecorator(
      Tags.SPAN_KIND_CONSUMER,
      InternalSpanTypes.MESSAGE_CONSUMER,
      SpanNaming
        .instance()
        .namingSchema()
        .messaging()
        .inboundService(PUBSUB, Config.get().isGooglePubSubLegacyTracingEnabled())
  );
  private final String spanKind;
  private final CharSequence spanType;
  private final Supplier<String> serviceNameSupplier;

  protected PubSubDecorator(
      String spanKind,
      CharSequence spanType,
      Supplier<String> serviceNameSupplier
  ) {
    this.spanKind = spanKind;
    this.spanType = spanType;
    this.serviceNameSupplier = serviceNameSupplier;
  }

  @Override
  protected CharSequence spanType() {
    return spanType;
  }

  @Override
  protected String[] instrumentationNames() {
    return new String[] {"google-pubsub"};
  }

  @Override
  protected String service() {
    return serviceNameSupplier.get();
  }

  @Override
  protected CharSequence component() {
    return JAVA_PUBSUB;
  }

  @Override
  protected String spanKind() {
    return spanKind;
  }

  public AgentSpan startConsumeSpan(final PubsubMessage message, final String subscription) {
    final AgentSpanContext spanContext =
        extractContextAndGetSpanContext(message, TextMapExtractAdapter.GETTER);
    final AgentSpan span = startSpan(JAVA_PUBSUB.toString(), PUBSUB_CONSUME, spanContext);
    final CharSequence parsedSubscription = extractSubscription(subscription);
    DataStreamsTags tags =
        createWithSubscription("google-pubsub", INBOUND, parsedSubscription.toString());
    final Timestamp publishTime = message.getPublishTime();
    // FIXME: use full nanosecond resolution when this method will accept nanos
    AgentTracer
      .get()
      .getDataStreamsMonitoring()
      .setCheckpoint(
          span,
          DataStreamsContext.create(
              tags,
              publishTime.getSeconds() * 1_000 + publishTime.getNanos() / (int) 1e6,
              message.getSerializedSize()
          )
      );
    afterStart(span);
    span.setResourceName(CONSUMER_RESOURCE_NAME_CACHE.computeIfAbsent(
        parsedSubscription,
        CONSUMER_PREFIX
    ));
    // The received message does not name its topic, so only the subscription is known here.
    final String subscriptionPath =
        SUBSCRIPTION_PATH_CACHE.computeIfAbsent(subscription, PubSubDecorator::fullSubscriptionPath);
    if (subscriptionPath != null) {
      span.setTag(InstrumentationTags.GCP_PUBSUB_SUBSCRIPTION_NAME, subscriptionPath);
    }
    return span;
  }

  public void onProduce(final AgentSpan span, final CharSequence topic, final String fullTopic) {
    span.setResourceName(PRODUCER_RESOURCE_NAME_CACHE.computeIfAbsent(topic, PRODUCER_PREFIX));
    final String topicPath =
        TOPIC_PATH_CACHE.computeIfAbsent(fullTopic, PubSubDecorator::fullTopicPath);
    if (topicPath != null) {
      span.setTag(InstrumentationTags.GCP_PUBSUB_TOPIC_NAME, topicPath);
    }
  }

  /**
   * The name if it is a full {@code projects/<project>/topics/<topic>} path, else {@code null}.
   */
  static String fullTopicPath(final String name) {
    return FULL_TOPIC_PATH.matcher(name).matches() ? name : null;
  }

  /**
   * The name if it is a full {@code projects/<project>/subscriptions/<subscription>} path, else
   * {@code null}.
   */
  static String fullSubscriptionPath(final String name) {
    return FULL_SUBSCRIPTION_PATH.matcher(name).matches() ? name : null;
  }

  public CharSequence extractTopic(String fullTopic) {
    return TOPIC_NAME_CACHE.computeIfAbsent(fullTopic, TOPIC_EXTRACTION_FUNCTION);
  }

  public CharSequence extractSubscription(String fullSubscription) {
    return SUBSCRIPTION_NAME_CACHE.computeIfAbsent(
        fullSubscription,
        SUBSCRIPTION_EXTRACTION_FUNCTION
    );
  }
}
