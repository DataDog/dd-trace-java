package datadog.trace.instrumentation.jms;

import static datadog.trace.api.datastreams.DataStreamsTags.Direction.INBOUND;
import static datadog.trace.api.datastreams.DataStreamsTags.Direction.OUTBOUND;
import static datadog.trace.api.datastreams.DataStreamsTags.create;
import static datadog.trace.bootstrap.instrumentation.api.AgentPropagation.DSM_CONCERN;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.startSpan;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.traceConfig;
import static datadog.trace.bootstrap.instrumentation.api.InstrumentationTags.RECORD_QUEUE_TIME_MS;
import static datadog.trace.instrumentation.jms.MessageExtractAdapter.GETTER;
import static java.util.concurrent.TimeUnit.MILLISECONDS;

import datadog.context.propagation.Propagators;
import datadog.trace.api.Config;
import datadog.trace.api.Functions.Join;
import datadog.trace.api.Functions.PrefixJoin;
import datadog.trace.api.cache.DDCache;
import datadog.trace.api.cache.DDCaches;
import datadog.trace.api.datastreams.DataStreamsContext;
import datadog.trace.api.datastreams.DataStreamsTags;
import datadog.trace.api.datastreams.PathwayContext;
import datadog.trace.api.naming.SpanNaming;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentSpanContext;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.bootstrap.instrumentation.api.InternalSpanTypes;
import datadog.trace.bootstrap.instrumentation.api.TagContext;
import datadog.trace.bootstrap.instrumentation.api.Tags;
import datadog.trace.bootstrap.instrumentation.api.UTF8BytesString;
import datadog.trace.bootstrap.instrumentation.decorator.MessagingClientDecorator;
import datadog.trace.bootstrap.instrumentation.jms.MessageConsumerState;
import datadog.trace.util.ClassLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;
import javax.jms.Destination;
import javax.jms.JMSException;
import javax.jms.Message;
import javax.jms.MessageProducer;
import javax.jms.Queue;
import javax.jms.QueueSender;
import javax.jms.TemporaryQueue;
import javax.jms.TemporaryTopic;
import javax.jms.Topic;
import javax.jms.TopicPublisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class JMSDecorator extends MessagingClientDecorator {
  private static final Logger log = LoggerFactory.getLogger(JMSDecorator.class);

  public static final CharSequence JMS = UTF8BytesString.create("jms");
  public static final CharSequence JMS_CONSUME =
      UTF8BytesString.create(
          SpanNaming.instance().namingSchema().messaging().inboundOperation(JMS.toString()));
  public static final CharSequence JMS_PRODUCE =
      UTF8BytesString.create(
          SpanNaming.instance().namingSchema().messaging().outboundOperation(JMS.toString()));
  public static final CharSequence JMS_DELIVER = UTF8BytesString.create("jms.deliver");

  public static final boolean JMS_LEGACY_TRACING = Config.get().isJmsLegacyTracingEnabled();

  public static final boolean TIME_IN_QUEUE_ENABLED =
      Config.get().isTimeInQueueEnabled(!JMS_LEGACY_TRACING, "jms");
  public static final String JMS_PRODUCED_KEY = "x_datadog_jms_produced";
  public static final String JMS_BATCH_ID_KEY = "x_datadog_jms_batch_id";

  private static final Join QUEUE_JOINER = PrefixJoin.of("Queue ");
  private static final Join TOPIC_JOINER = PrefixJoin.of("Topic ");

  private final DDCache<CharSequence, CharSequence> resourceNameCache =
      DDCaches.newFixedSizeCache(32);

  private final String resourcePrefix;

  private final UTF8BytesString queueTempResourceName;
  private final UTF8BytesString topicTempResourceName;

  private final Function<CharSequence, CharSequence> queueResourceJoiner;
  private final Function<CharSequence, CharSequence> topicResourceJoiner;

  private final String spanKind;
  private final CharSequence spanType;
  private final Supplier<String> serviceNameSupplier;

  public static final JMSDecorator PRODUCER_DECORATE =
      new JMSDecorator(
          "Produced for ",
          Tags.SPAN_KIND_PRODUCER,
          InternalSpanTypes.MESSAGE_PRODUCER,
          SpanNaming.instance()
              .namingSchema()
              .messaging()
              .outboundService("jms", JMS_LEGACY_TRACING));

  public static final JMSDecorator CONSUMER_DECORATE =
      new JMSDecorator(
          "Consumed from ",
          Tags.SPAN_KIND_CONSUMER,
          InternalSpanTypes.MESSAGE_CONSUMER,
          SpanNaming.instance()
              .namingSchema()
              .messaging()
              .inboundService("jms", JMS_LEGACY_TRACING));

  public static final JMSDecorator BROKER_DECORATE =
      new JMSDecorator(
          "",
          Tags.SPAN_KIND_BROKER,
          InternalSpanTypes.MESSAGE_BROKER,
          SpanNaming.instance().namingSchema().messaging().timeInQueueService(JMS.toString()));

  public JMSDecorator(
      String resourcePrefix,
      String spanKind,
      CharSequence spanType,
      Supplier<String> serviceNameSupplier) {
    this.resourcePrefix = resourcePrefix;

    this.queueTempResourceName = UTF8BytesString.create(resourcePrefix + "Temporary Queue");
    this.topicTempResourceName = UTF8BytesString.create(resourcePrefix + "Temporary Topic");

    this.queueResourceJoiner = QUEUE_JOINER.curry(resourcePrefix);
    this.topicResourceJoiner = TOPIC_JOINER.curry(resourcePrefix);

    this.spanKind = spanKind;
    this.spanType = spanType;
    this.serviceNameSupplier = serviceNameSupplier;
  }

  public static void logJMSException(JMSException ex) {
    if (log.isDebugEnabled()) {
      log.debug("JMS exception during instrumentation", ex);
    }
  }

  public static String messageTechnology(Message m) {
    if (null == m) {
      return "null";
    }

    String messageClass = m.getClass().getName();

    if (messageClass.startsWith("com.amazon.sqs")) {
      return "sqs";
    } else if (messageClass.startsWith("com.ibm")) {
      return "ibmmq";
    } else if (messageClass.startsWith("org.apache.activemq.artemis")) {
      return "artemis";
    } else if (messageClass.startsWith("org.apache.activemq")) {
      return "activemq";
    } else {
      return "jms";
    }
  }

  public static AgentSpan startConsumeSpan(
      MessageConsumerState consumerState, Message message, AgentSpanContext propagatedContext) {
    long startMillis = GETTER.extractTimeInQueueStart(message);
    if (startMillis == 0 || !TIME_IN_QUEUE_ENABLED) {
      return startSpan("jms", JMS_CONSUME, propagatedContext);
    }
    PathwayContext messagePathway = null;
    if (propagatedContext instanceof TagContext) {
      messagePathway = propagatedContext.getPathwayContext();
      ((TagContext) propagatedContext).withPathwayContext(null);
    }
    long batchId = GETTER.extractMessageBatchId(message);
    AgentSpan timeInQueue = consumerState.getTimeInQueueSpan(batchId);
    if (null == timeInQueue) {
      timeInQueue =
          startSpan("jms", JMS_DELIVER, propagatedContext, MILLISECONDS.toMicros(startMillis));
      BROKER_DECORATE.afterStart(timeInQueue);
      BROKER_DECORATE.onTimeInQueue(
          timeInQueue, consumerState.getBrokerResourceName(), consumerState.getBrokerServiceName());
      consumerState.setTimeInQueueSpan(batchId, timeInQueue);
    }
    AgentSpan span = startSpan("jms", JMS_CONSUME, timeInQueue.spanContext());
    span.spanContext().mergePathwayContext(messagePathway);
    return span;
  }

  public static void setOutboundCheckpoint(
      AgentSpan span, Message message, String destinationName, boolean propagationEnabled) {
    if (null == message
        || null == destinationName
        || destinationName.isEmpty()
        || !traceConfig().isDataStreamsEnabled()) {
      return;
    }
    final String tech = messageTechnology(message);
    if (!"sqs".equals(tech)) {
      DataStreamsTags tags = create(tech, OUTBOUND, destinationName);
      if ("ibmmq".equals(tech) || !propagationEnabled) {
        AgentTracer.get()
            .getDataStreamsMonitoring()
            .setCheckpoint(span, DataStreamsContext.fromTags(tags));
      } else {
        Propagators.forConcern(DSM_CONCERN)
            .inject(
                span.with(DataStreamsContext.fromTags(tags)), message, MessageInjectAdapter.SETTER);
      }
    }
  }

  public static void setInboundCheckpoint(
      AgentSpan span, Message message, CharSequence destinationName) {
    if (null == message
        || null == destinationName
        || destinationName.length() == 0
        || !traceConfig().isDataStreamsEnabled()) {
      return;
    }
    final String tech = messageTechnology(message);
    if (!"sqs".equals(tech)) {
      DataStreamsTags tags = create(tech, INBOUND, destinationName.toString());
      AgentTracer.get()
          .getDataStreamsMonitoring()
          .setCheckpoint(span, DataStreamsContext.fromTags(tags));
    }
  }

  @Override
  protected String[] instrumentationNames() {
    return new String[] {"jms"};
  }

  @Override
  protected CharSequence spanType() {
    return spanType;
  }

  @Override
  protected String service() {
    return serviceNameSupplier.get();
  }

  @Override
  protected CharSequence component() {
    return JMS;
  }

  @Override
  protected String spanKind() {
    return spanKind;
  }

  public void onConsume(AgentSpan span, Message message, CharSequence resourceName) {
    if (null != resourceName) {
      span.setResourceName(resourceName);
    }

    try {
      final long produceTime = message.getJMSTimestamp();
      if (produceTime > 0) {
        final long consumeTime = TimeUnit.NANOSECONDS.toMillis(span.getStartTime());
        span.setTag(RECORD_QUEUE_TIME_MS, Math.max(0L, consumeTime - produceTime));
      }
    } catch (Exception e) {
      log.debug("Unable to get jms timestamp", e);
    }
  }

  public void onProduce(AgentSpan span, CharSequence resourceName) {
    if (null != resourceName) {
      span.setResourceName(resourceName);
    }
  }

  public static boolean canInject(Message message) {
    // JMS->SQS already stores the trace context in 'X-Amzn-Trace-Id' / 'AWSTraceHeader',
    // so skip storing same context again to avoid SQS limit of 10 attributes per message.
    return !message.getClass().getName().startsWith("com.amazon.sqs.javamessaging");
  }

  public void onTimeInQueue(AgentSpan span, CharSequence resourceName, String serviceName) {
    if (null != resourceName) {
      span.setResourceName(resourceName);
    }
    if (null != serviceName) {
      span.setServiceName(serviceName, component());
    }
  }

  private static final String TIBCO_TMP_PREFIX = "$TMP$";

  /**
   * Sanitizes destination names to remove Kafka Connect schema-derived suffixes. When Kafka
   * Connect's IBM MQ connectors are used with schema converters (Protobuf/JSON Schema), union or
   * optional fields may get index suffixes like _messagebody_0 appended to the queue name.
   */
  private static String sanitizeDestinationName(String name) {
    if (name == null || name.isEmpty()) {
      return name;
    }

    int len = name.length();

    // Check if name ends with digits (the schema index suffix)
    if (!Character.isDigit(name.charAt(len - 1))) {
      return name;
    }

    // Find the underscore before the trailing digits
    int underscoreBeforeDigits = name.lastIndexOf('_');
    if (underscoreBeforeDigits <= 0) {
      return name;
    }

    // Verify all characters after the underscore are digits
    for (int i = underscoreBeforeDigits + 1; i < len; i++) {
      if (!Character.isDigit(name.charAt(i))) {
        return name;
      }
    }

    // Find the underscore before the suffix word
    int underscoreBeforeSuffix = name.lastIndexOf('_', underscoreBeforeDigits - 1);
    if (underscoreBeforeSuffix < 0) {
      return name;
    }

    // Check if the suffix word is one of our known Kafka Connect schema suffixes (case insensitive)
    int suffixStart = underscoreBeforeSuffix + 1;
    int suffixLen = underscoreBeforeDigits - suffixStart;

    if (isKnownKafkaConnectSuffix(name, suffixStart, suffixLen)) {
      return name.substring(0, underscoreBeforeSuffix);
    }

    return name;
  }

  private static boolean isKnownKafkaConnectSuffix(String name, int start, int len) {
    return (len == 11 && name.regionMatches(true, start, "messagebody", 0, 11))
        || (len == 4 && name.regionMatches(true, start, "text", 0, 4))
        || (len == 5 && name.regionMatches(true, start, "bytes", 0, 5))
        || (len == 5 && name.regionMatches(true, start, "value", 0, 5))
        || (len == 3 && name.regionMatches(true, start, "map", 0, 3));
  }

  public CharSequence toResourceName(String destinationName, boolean isQueue) {
    if (null == destinationName) {
      return isQueue ? queueTempResourceName : topicTempResourceName;
    }
    Function<CharSequence, CharSequence> joiner =
        isQueue ? queueResourceJoiner : topicResourceJoiner;
    // some systems may have queues and topics with the same name - since we won't know which was
    // cached first we check the character after the initial prefix to see if it's Q (for Queue) -
    // if that's what we expect we can use the cached value, otherwise generate the correct name
    CharSequence resourceName = resourceNameCache.computeIfAbsent(destinationName, joiner);
    if ((resourceName.charAt(resourcePrefix.length()) == 'Q') == isQueue) {
      return resourceName;
    }
    return joiner.apply(destinationName);
  }

  /**
   * {@code getDestination} is {@code >= 1.1}; latched per class rather than ignored outright
   * because the {@code <=1.1} fallback costs an extra {@code instanceOf}.
   */
  private static final ClassLatch<MessageProducer, Destination, JMSException>
      GET_DESTINATION_LATCH =
          new ClassLatch<MessageProducer, Destination, JMSException>() {
            @Override
            protected Destination apply(MessageProducer target) throws JMSException {
              return handleAbstractMethod(
                  target, "getDestination", MessageProducer::getDestination);
            }

            @Override
            protected Destination fallback(MessageProducer target) throws JMSException {
              // <=1.1 getDestination is not available so we need to pay an additional instanceOf
              if (target instanceof QueueSender) {
                return ((QueueSender) target).getQueue();
              }
              return ((TopicPublisher) target).getTopic();
            }
          };

  public Destination getDestination(final MessageProducer messageProducer) throws JMSException {
    return GET_DESTINATION_LATCH.tryApply(messageProducer);
  }

  public String getDestinationName(Destination destination) {
    String name = null;
    try {
      if (destination instanceof Queue) {
        // WebLogic mixes all JMS Destination interfaces in a single base type which means we can't
        // rely on instanceof and have to instead check the result of getQueueName vs getTopicName
        if (!(destination instanceof TemporaryQueue) || isWebLogicDestination(destination)) {
          name = ((Queue) destination).getQueueName();
        }
      }
      // check Topic name if Queue name is null because this might be a WebLogic destination
      if (null == name && destination instanceof Topic) {
        if (!(destination instanceof TemporaryTopic) || isWebLogicDestination(destination)) {
          name = ((Topic) destination).getTopicName();
        }
      }
    } catch (Exception e) {
      log.debug("Unable to get jms destination name", e);
    }
    if (null != name && !name.startsWith(TIBCO_TMP_PREFIX)) {
      // Sanitize Kafka Connect schema-derived suffixes from queue/topic names
      return sanitizeDestinationName(name);
    }
    return null;
  }

  public boolean isQueue(Destination destination) {
    try {
      // handle WebLogic by treating everything as a Queue unless it's a Topic with a name
      return !(destination instanceof Topic) || null == ((Topic) destination).getTopicName();
    } catch (Exception e) {
      return true; // assume it's a Queue if we can't check the details
    }
  }

  private static boolean isWebLogicDestination(Destination destination) {
    return destination.getClass().getName().startsWith("weblogic.jms.common.");
  }
}
