package datadog.trace.instrumentation.aws.v2;

import static datadog.trace.api.KnownTags.AWS_AGENT;
import static datadog.trace.api.KnownTags.AWS_BUCKET_NAME;
import static datadog.trace.api.KnownTags.AWS_EXECUTION_ARN;
import static datadog.trace.api.KnownTags.AWS_FUNCTION_ARN;
import static datadog.trace.api.KnownTags.AWS_FUNCTION_NAME;
import static datadog.trace.api.KnownTags.AWS_OBJECT_KEY;
import static datadog.trace.api.KnownTags.AWS_OPERATION;
import static datadog.trace.api.KnownTags.AWS_QUEUE_NAME;
import static datadog.trace.api.KnownTags.AWS_QUEUE_URL;
import static datadog.trace.api.KnownTags.AWS_REQUESTID;
import static datadog.trace.api.KnownTags.AWS_SERVICE;
import static datadog.trace.api.KnownTags.AWS_STATE_MACHINE_ARN;
import static datadog.trace.api.KnownTags.AWS_STORAGE_CLASS;
import static datadog.trace.api.KnownTags.AWS_STREAM_ARN;
import static datadog.trace.api.KnownTags.AWS_STREAM_NAME;
import static datadog.trace.api.KnownTags.AWS_TABLE_ARN;
import static datadog.trace.api.KnownTags.AWS_TABLE_NAME;
import static datadog.trace.api.KnownTags.AWS_TOPIC_ARN;
import static datadog.trace.api.KnownTags.AWS_TOPIC_NAME;
import static datadog.trace.api.KnownTags.BUCKETNAME;
import static datadog.trace.api.KnownTags.DD_PEER_SERVICE_SOURCE;
import static datadog.trace.api.KnownTags.HTTP_REQUEST_CONTENT_LENGTH;
import static datadog.trace.api.KnownTags.HTTP_RESPONSE_CONTENT_LENGTH;
import static datadog.trace.api.KnownTags.PEER_SERVICE;
import static datadog.trace.api.KnownTags.QUEUENAME;
import static datadog.trace.api.KnownTags.STREAMNAME;
import static datadog.trace.api.KnownTags.TABLENAME;
import static datadog.trace.api.KnownTags.TOPICNAME;
import static datadog.trace.api.KnownTags.TOP_LEVEL_AWS_SERVICE;
import static datadog.trace.api.datastreams.DataStreamsContext.create;
import static datadog.trace.api.datastreams.DataStreamsTags.Direction.INBOUND;
import static datadog.trace.api.datastreams.DataStreamsTags.Direction.OUTBOUND;
import static datadog.trace.api.datastreams.DataStreamsTags.create;
import static datadog.trace.api.datastreams.DataStreamsTags.createWithDataset;
import static datadog.trace.bootstrap.instrumentation.api.AgentSpan.fromContext;
import static datadog.trace.bootstrap.instrumentation.api.AgentTracer.traceConfig;
import static datadog.trace.bootstrap.instrumentation.api.URIUtils.urlFileName;

import datadog.context.Context;
import datadog.context.propagation.CarrierSetter;
import datadog.trace.api.Config;
import datadog.trace.api.ConfigDefaults;
import datadog.trace.api.GenericClassValue;
import datadog.trace.api.cache.DDCache;
import datadog.trace.api.cache.DDCaches;
import datadog.trace.api.datastreams.AgentDataStreamsMonitoring;
import datadog.trace.api.datastreams.DataStreamsTags;
import datadog.trace.api.datastreams.PathwayContext;
import datadog.trace.api.datastreams.SnsTopicNames;
import datadog.trace.api.internal.VisibleForTesting;
import datadog.trace.api.naming.SpanNaming;
import datadog.trace.bootstrap.InstanceStore;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.bootstrap.instrumentation.api.InstrumentationTags;
import datadog.trace.bootstrap.instrumentation.api.ResourceNamePriorities;
import datadog.trace.bootstrap.instrumentation.api.UTF8BytesString;
import datadog.trace.bootstrap.instrumentation.decorator.HttpClientDecorator;
import datadog.trace.instrumentation.aws.AwsAccountIdentity;
import datadog.trace.payloadtags.PayloadTagsData;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import javax.annotation.Nonnull;
import javax.annotation.ParametersAreNonnullByDefault;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.signer.AwsSignerExecutionAttribute;
import software.amazon.awssdk.awscore.AwsResponse;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.core.SdkField;
import software.amazon.awssdk.core.SdkPojo;
import software.amazon.awssdk.core.SdkRequest;
import software.amazon.awssdk.core.SdkResponse;
import software.amazon.awssdk.core.exception.SdkServiceException;
import software.amazon.awssdk.core.interceptor.ExecutionAttribute;
import software.amazon.awssdk.core.interceptor.ExecutionAttributes;
import software.amazon.awssdk.core.interceptor.SdkExecutionAttribute;
import software.amazon.awssdk.http.SdkHttpRequest;
import software.amazon.awssdk.http.SdkHttpResponse;

public class AwsSdkClientDecorator extends HttpClientDecorator<SdkHttpRequest, SdkHttpResponse>
    implements CarrierSetter<SdkHttpRequest.Builder> {
  public static final AwsSdkClientDecorator DECORATE = new AwsSdkClientDecorator();
  private static final DDCache<String, CharSequence> CACHE =
      DDCaches.newFixedSizeCache(128); // cloud services can have high cardinality

  static final CharSequence COMPONENT_NAME = UTF8BytesString.create("java-aws-sdk");

  // We only want tag interceptor to take priority
  private static final byte RESOURCE_NAME_PRIORITY = ResourceNamePriorities.TAG_INTERCEPTOR - 1;

  public static final boolean AWS_LEGACY_TRACING = Config.get().isAwsLegacyTracingEnabled();

  public static final boolean SQS_LEGACY_TRACING = Config.get().isSqsLegacyTracingEnabled();

  private static final String SQS_SERVICE_NAME =
      AWS_LEGACY_TRACING || SQS_LEGACY_TRACING ? "sqs" : Config.get().getServiceName();

  private static final String SNS_SERVICE_NAME =
      SpanNaming.instance().namingSchema().cloud().serviceForRequest("aws", "sns");
  private static final String GENERIC_SERVICE_NAME =
      SpanNaming.instance().namingSchema().cloud().serviceForRequest("aws", null);

  private static final Pattern TABLE_ARN_PATTERN =
      Pattern.compile("^arn:[^:]+:dynamodb:[^:]+:[0-9]{12}:table/[^/]+$");

  private static final Set<String> KINESIS_PUT_RECORD_OPERATION_NAMES;

  static {
    KINESIS_PUT_RECORD_OPERATION_NAMES = new HashSet<>();
    KINESIS_PUT_RECORD_OPERATION_NAMES.add("PutRecord");
    KINESIS_PUT_RECORD_OPERATION_NAMES.add("PutRecords");
  }

  private static final Set<String> SNS_PUBLISH_OPERATION_NAMES;

  static {
    SNS_PUBLISH_OPERATION_NAMES = new HashSet<>();
    SNS_PUBLISH_OPERATION_NAMES.add("Publish");
    SNS_PUBLISH_OPERATION_NAMES.add("PublishBatch");
  }

  public static final ExecutionAttribute<String> KINESIS_STREAM_ARN_ATTRIBUTE =
      InstanceStore.of(ExecutionAttribute.class)
          .getOrCreate("KinesisStreamArn", () -> new ExecutionAttribute<>("KinesisStreamArn"));

  // ExpectedBucketOwner is carried from the request to the response so the account is only tagged
  // once S3 has accepted it (a mismatch is rejected with 403).
  public static final ExecutionAttribute<String> EXPECTED_BUCKET_OWNER_ATTRIBUTE =
      InstanceStore.of(ExecutionAttribute.class)
          .getOrCreate(
              "DatadogExpectedBucketOwner",
              () -> new ExecutionAttribute<>("DatadogExpectedBucketOwner"));

  // Marks a DynamoDB request whose TableName is a bare name, so its owner is read from the signing
  // credentials once they are resolved.
  public static final ExecutionAttribute<Boolean> DYNAMODB_BARE_TABLE_NAME_ATTRIBUTE =
      InstanceStore.of(ExecutionAttribute.class)
          .getOrCreate(
              "DatadogDynamoDbBareTableName",
              () -> new ExecutionAttribute<>("DatadogDynamoDbBareTableName"));

  // not static because this object would be ClassLoader specific if multiple SDK instances were
  // loaded by different loaders
  private SdkField<Instant> kinesisApproximateArrivalTimestampField = null;

  public CharSequence spanName(final ExecutionAttributes attributes) {
    final String awsServiceName = attributes.getAttribute(SdkExecutionAttribute.SERVICE_NAME);
    final String awsOperationName = attributes.getAttribute(SdkExecutionAttribute.OPERATION_NAME);

    final String qualifiedName = awsServiceName + "." + awsOperationName;

    return CACHE.computeIfAbsent(
        qualifiedName,
        s ->
            SpanNaming.instance()
                .namingSchema()
                .cloud()
                .operationForRequest(
                    "aws", attributes.getAttribute(SdkExecutionAttribute.SERVICE_NAME), s));
  }

  public void onSdkRequest(
      final Context context,
      final SdkRequest request,
      final SdkHttpRequest httpRequest,
      final ExecutionAttributes attributes) {
    final AgentSpan span = fromContext(context);
    final String awsServiceName = attributes.getAttribute(SdkExecutionAttribute.SERVICE_NAME);
    final String awsOperationName = attributes.getAttribute(SdkExecutionAttribute.OPERATION_NAME);
    onOperation(span, awsServiceName, awsOperationName);

    Config config = Config.get();
    if (config.isCloudRequestPayloadTaggingEnabled()
        && config.isCloudPayloadTaggingEnabledFor(awsServiceName)) {
      awsPojoToTags(span, ConfigDefaults.DEFAULT_TRACE_CLOUD_PAYLOAD_REQUEST_TAG, request);
    }

    // S3
    request.getValueForField("Bucket", String.class).ifPresent(name -> setBucketName(span, name));
    if ("s3".equalsIgnoreCase(awsServiceName)) {
      // S3 enforces ExpectedBucketOwner (403 on mismatch), so it names the owner only once the
      // request has succeeded. Remember it here and tag it from the successful response.
      String expectedBucketOwner =
          request.getValueForField("ExpectedBucketOwner", String.class).orElse(null);
      if (AwsAccountIdentity.isAccountId(expectedBucketOwner)) {
        attributes.putAttribute(EXPECTED_BUCKET_OWNER_ATTRIBUTE, expectedBucketOwner);
      }
      // gate "Key" extraction to S3 — DynamoDB's Key is Map<String, AttributeValue>, would CCE
      request.getValueForField("Key", String.class).ifPresent(key -> setObjectKey(span, key));
      if (traceConfig().isDataStreamsEnabled()) {
        span.setTag(HTTP_REQUEST_CONTENT_LENGTH, getRequestContentLength(httpRequest));
      }
    }

    request
        .getValueForField("StorageClass", String.class)
        .ifPresent(storageClass -> span.setTag(AWS_STORAGE_CLASS, storageClass));

    // SQS
    request
        .getValueForField("QueueUrl", String.class)
        .ifPresent(url -> {
          span.setTag(AWS_QUEUE_URL, url);
          setPeerService(span, InstrumentationTags.AWS_QUEUE_URL, url);
          String queueName = urlFileName(url);
          if (!queueName.isEmpty()) {
            setQueueName(span, queueName);
          }
        });
    request.getValueForField("QueueName", String.class).ifPresent(name -> setQueueName(span, name));

    // SNS. TargetArn may identify a mobile platform endpoint, so only TopicArn is a topic ARN.
    Optional<String> snsTopicArn = request.getValueForField("TopicArn", String.class);
    snsTopicArn.ifPresent(arn -> span.setTag(AWS_TOPIC_ARN, arn));
    Optional<String> snsTargetArn =
        snsTopicArn.isPresent() ? snsTopicArn : request.getValueForField("TargetArn", String.class);
    Optional<String> snsTopicName =
        snsTargetArn.map(arn -> arn.substring(arn.lastIndexOf(':') + 1));
    snsTopicName.ifPresent(topic -> setTopicName(span, topic));

    // Kinesis
    request
        .getValueForField("StreamName", String.class)
        .ifPresent(name -> setStreamName(span, name));
    Optional<String> kinesisStreamArn = request.getValueForField("StreamARN", String.class);
    kinesisStreamArn.ifPresent(streamArn -> {
      span.setTag(AWS_STREAM_ARN, streamArn);
      if (traceConfig().isDataStreamsEnabled()) {
        attributes.putAttribute(KINESIS_STREAM_ARN_ATTRIBUTE, streamArn);
      }
      int streamNameStart = streamArn.indexOf(":stream/");
      if (streamNameStart >= 0) {
        setStreamName(span, streamArn.substring(streamNameStart + 8));
      }
    });

    // DynamoDB. Other services (Timestream, Keyspaces, Athena, ...) also have TableName members;
    // only DynamoDB resolves a bare name in the caller's account, so only it gets the ownership
    // enrichment. Everything else keeps the plain table name tags.
    String tableName = request.getValueForField("TableName", String.class).orElse(null);
    if (tableName != null) {
      if ("dynamodb".equalsIgnoreCase(awsServiceName)) {
        onDynamoDbTable(span, tableName, attributes);
      } else {
        setTableName(span, tableName, isTableArn(tableName));
      }
    }

    // Step Functions. getValueForField matches the API model's member name verbatim, and the
    // Step Functions model declares its members in lowerCamelCase (unlike SNS "TopicArn" or
    // DynamoDB "TableName"), so "StateMachineArn" would never match here.
    request
        .getValueForField("stateMachineArn", String.class)
        .ifPresent(arn -> span.setTag(AWS_STATE_MACHINE_ARN, arn));
    request
        .getValueForField("executionArn", String.class)
        .ifPresent(arn -> span.setTag(AWS_EXECUTION_ARN, arn));

    // Lambda. FunctionName accepts a bare name, name:qualifier, partial ARN
    // (account:function:name) or full ARN, and cross-account/cross-Region invokes require a full
    // ARN, so pass-through would fragment aws.function.name across forms. Normalize the name and
    // only emit aws.function.arn when the request carries a full ARN. A separate Qualifier field
    // never changes the resource name.
    if ("lambda".equalsIgnoreCase(awsServiceName)) {
      request
          .getValueForField("FunctionName", String.class)
          .ifPresent(name -> setFunctionIdentity(span, name));
    }

    // DSM
    if (traceConfig().isDataStreamsEnabled()) {
      if (kinesisStreamArn.isPresent()
          && "kinesis".equalsIgnoreCase(awsServiceName)
          && KINESIS_PUT_RECORD_OPERATION_NAMES.contains(awsOperationName)) {
        // https://github.com/DataDog/dd-trace-py/blob/864abb6c99e1cb0449904260bac93e8232261f2a/ddtrace/contrib/botocore/patch.py#L368
        List records =
            request
                .getValueForField("Records", List.class)
                .orElse(Collections.singletonList(request)); // For PutRecord use request

        for (Object ignored : records) {
          AgentTracer.get()
              .getDataStreamsMonitoring()
              .setProduceCheckpoint("kinesis", kinesisStreamArn.get());
        }
      } else if (snsTopicName.isPresent()
          && "sns".equalsIgnoreCase(awsServiceName)
          && SNS_PUBLISH_OPERATION_NAMES.contains(awsOperationName)) {
        // Unlike the span tags, the DSM topic of an endpoint is its application, not the endpoint
        // id
        String dsmTopicName = SnsTopicNames.fromTopicName(snsTopicName.get());
        if (dsmTopicName != null) {
          List entries =
              request
                  .getValueForField("PublishBatchRequestEntries", List.class)
                  .orElse(Collections.singletonList(request));

          for (Object ignored : entries) {
            AgentTracer.get().getDataStreamsMonitoring().setProduceCheckpoint("sns", dsmTopicName);
          }
        }
      }
    }

    // Set peer.service based on Config for serverless functions
    if (Config.get().isAwsServerless()) {
      URI uri = httpRequest.getUri();
      String hostname = uri.getHost();
      if (uri.getPort() != -1) {
        hostname = hostname + ":" + uri.getPort();
      }

      span.setTag(PEER_SERVICE, hostname);
      span.setTag(DD_PEER_SERVICE_SOURCE, "peer.service");
    }
  }

  private static void onOperation(
      final AgentSpan span, final String awsServiceName, final String awsOperationName) {
    String awsRequestName = awsServiceName + "." + awsOperationName;
    span.setResourceName(awsRequestName, RESOURCE_NAME_PRIORITY);

    switch (awsRequestName) {
      case "Sqs.SendMessage":
      case "Sqs.SendMessageBatch":
      case "Sqs.ReceiveMessage":
      case "Sqs.DeleteMessage":
      case "Sqs.DeleteMessageBatch":
        if (SQS_SERVICE_NAME != null) {
          span.setServiceName(SQS_SERVICE_NAME, COMPONENT_NAME);
        }
        break;
      case "Sns.PublishBatch":
      case "Sns.Publish":
        if (SNS_SERVICE_NAME != null) {
          span.setServiceName(SNS_SERVICE_NAME, COMPONENT_NAME);
        }
        break;
      default:
        if (GENERIC_SERVICE_NAME != null) {
          span.setServiceName(GENERIC_SERVICE_NAME, COMPONENT_NAME);
        }
        break;
    }
    span.setTag(AWS_AGENT, COMPONENT_NAME);
    span.setTag(AWS_SERVICE, awsServiceName);
    span.setTag(TOP_LEVEL_AWS_SERVICE, awsServiceName);
    span.setTag(AWS_OPERATION, awsOperationName);
  }

  private static void setPeerService(
      @Nonnull final AgentSpan span, @Nonnull final String precursor, @Nonnull final String value) {
    if (SpanNaming.instance().namingSchema().peerService().supports()) {
      span.setTag(PEER_SERVICE, value);
      span.setTag(DD_PEER_SERVICE_SOURCE, precursor);
    }
  }

  /**
   * Tags the owning account of the table. A table ARN carries it. A bare name (no colon) is, by
   * DynamoDB's documented contract, resolved in the requestor's own account, so the account owning
   * the signing credentials is the table owner. A value that is neither a valid table ARN nor a
   * bare name, such as a malformed {@code arn:} string, gets no account. The aws.table.name,
   * tablename and peer.service tags keep the TableName value as given.
   */
  private static void onDynamoDbTable(
      final AgentSpan span, final String tableName, final ExecutionAttributes attributes) {
    boolean tableArn = isTableArn(tableName);
    setTableName(span, tableName, tableArn);
    if (tableArn) {
      String account = AwsAccountIdentity.arnAccount(tableName);
      if (account != null) {
        span.setTag(InstrumentationTags.AWS_ACCOUNT, account);
      }
    } else if (tableName.indexOf(':') < 0) {
      // The signing identity is not resolved yet on SDK 2.47+ (auth scheme resolution runs as a
      // pipeline stage after afterMarshalling), so the account is tagged in onSignedRequest.
      attributes.putAttribute(DYNAMODB_BARE_TABLE_NAME_ATTRIBUTE, Boolean.TRUE);
    }
  }

  /** Called from beforeTransmission, once the request is signed and its identity is resolved. */
  public void onSignedRequest(final AgentSpan span, final ExecutionAttributes attributes) {
    if (Boolean.TRUE.equals(attributes.getAttribute(DYNAMODB_BARE_TABLE_NAME_ATTRIBUTE))) {
      String account = dynamoDbOwnerAccountFromCredentials(attributes);
      if (account != null) {
        span.setTag(InstrumentationTags.AWS_ACCOUNT, account);
      }
    }
  }

  /**
   * Owner of a bare-name DynamoDB table, obtained from the signing credentials only because
   * DynamoDB guarantees that a bare name addresses a table in the requestor's own account. This is
   * not a general caller-account source and must not be reused for services that support
   * cross-account resource addressing. The account is absent on older SDKs and for providers that
   * do not expose {@code AwsCredentialsIdentity.accountId()}.
   */
  private static String dynamoDbOwnerAccountFromCredentials(final ExecutionAttributes attributes) {
    final AwsCredentials credentials;
    try {
      // The SDK may invoke the identity's accountId() while deriving AWS_CREDENTIALS.
      credentials = attributes.getAttribute(AwsSignerExecutionAttribute.AWS_CREDENTIALS);
    } catch (VirtualMachineError | ThreadDeath fatal) {
      throw fatal;
    } catch (Throwable ignored) {
      return null;
    }
    return credentials == null ? null : credentialsAccountId(credentials);
  }

  // Optional<String> accountId() was introduced on AwsCredentialsIdentity after 2.2.0, an interface
  // that does not exist at the 2.2.0 floor, so it is looked up by name per credentials class. The
  // handle is kept on the class itself (ClassValue) rather than in a static map: a credentials
  // class from an application class loader must not be pinned by instrumentation state. The handle
  // is adapted once to (Object)Optional so every call is an invokeExact. A missing method is
  // recorded as this sentinel.
  private static final MethodHandle NO_ACCOUNT_ID_GETTER =
      MethodHandles.constant(Optional.class, Optional.empty());
  private static final ClassValue<MethodHandle> ACCOUNT_ID_GETTERS =
      GenericClassValue.of(AwsSdkClientDecorator::accountIdGetter);

  // A credentials class that is not public (an application's own private implementation) cannot be
  // looked up directly, so the public supertypes it implements, such as AwsCredentialsIdentity, are
  // tried as well. The handle dispatches to the implementation either way.
  private static MethodHandle accountIdGetter(final Class<?> type) {
    for (Class<?> c = type; c != null; c = c.getSuperclass()) {
      MethodHandle getter = accountIdGetterOn(c);
      if (getter != null) {
        return getter;
      }
    }
    return NO_ACCOUNT_ID_GETTER;
  }

  private static MethodHandle accountIdGetterOn(final Class<?> type) {
    try {
      return MethodHandles.publicLookup()
          .findVirtual(type, "accountId", MethodType.methodType(Optional.class))
          .asType(MethodType.methodType(Optional.class, Object.class));
    } catch (NoSuchMethodException | IllegalAccessException e) {
      for (Class<?> superinterface : type.getInterfaces()) {
        MethodHandle getter = accountIdGetterOn(superinterface);
        if (getter != null) {
          return getter;
        }
      }
      return null;
    }
  }

  static String credentialsAccountId(final AwsCredentials credentials) {
    return credentialsAccountId(credentials, ACCOUNT_ID_GETTERS);
  }

  @VisibleForTesting
  static String credentialsAccountId(
      final AwsCredentials credentials, final ClassValue<MethodHandle> getters) {
    try {
      MethodHandle getter = getters.get(credentials.getClass());
      if (getter == NO_ACCOUNT_ID_GETTER) {
        return null;
      }
      Optional<?> value = (Optional<?>) getter.invokeExact((Object) credentials);
      Object account = value == null ? null : value.orElse(null);
      if (account instanceof String && AwsAccountIdentity.isAccountId((String) account)) {
        return (String) account;
      }
    } catch (VirtualMachineError | ThreadDeath fatal) {
      // OutOfMemoryError, StackOverflowError, ...: never hide these from the application.
      throw fatal;
    } catch (Throwable ignored) {
      // Anything else (a provider failing to resolve, a linkage problem in the lookup) means the
      // account is not available for this request; it must not fail the application's call.
    }
    return null;
  }

  private static void setBucketOwner(AgentSpan span, String owner) {
    // aws_account only: the Agent's credit card obfuscator redacts 12-digit values under keys it
    // does not know, and aws_account is on its allow list.
    span.setTag(InstrumentationTags.AWS_ACCOUNT, owner);
  }

  private static void setBucketName(AgentSpan span, String name) {
    span.setTag(AWS_BUCKET_NAME, name);
    span.setTag(BUCKETNAME, name);
    setPeerService(span, InstrumentationTags.AWS_BUCKET_NAME, name);
  }

  private static void setObjectKey(AgentSpan span, String key) {
    span.setTag(AWS_OBJECT_KEY, key);
  }

  private static void setQueueName(AgentSpan span, String name) {
    span.setTag(AWS_QUEUE_NAME, name);
    span.setTag(QUEUENAME, name);
    setPeerService(span, InstrumentationTags.AWS_QUEUE_NAME, name);
  }

  private static void setTopicName(AgentSpan span, String name) {
    span.setTag(AWS_TOPIC_NAME, name);
    span.setTag(TOPICNAME, name);
    setPeerService(span, InstrumentationTags.AWS_TOPIC_NAME, name);
  }

  private static void setStreamName(AgentSpan span, String name) {
    span.setTag(AWS_STREAM_NAME, name);
    span.setTag(STREAMNAME, name);
    setPeerService(span, InstrumentationTags.AWS_STREAM_NAME, name);
  }

  private static void setTableName(AgentSpan span, String name, boolean tableArn) {
    if (tableArn) {
      span.setTag(AWS_TABLE_ARN, name);
    }
    span.setTag(AWS_TABLE_NAME, name);
    span.setTag(TABLENAME, name);
    setPeerService(span, InstrumentationTags.AWS_TABLE_NAME, name);
  }

  /**
   * Whether a DynamoDB {@code TableName} is a full table ARN, {@code
   * arn:<partition>:dynamodb:<region>:<account>:table/<name>}. Cross-account access requires one,
   * so it names the callee's account and Region.
   */
  static boolean isTableArn(String tableName) {
    return tableName.startsWith("arn:") && TABLE_ARN_PATTERN.matcher(tableName).matches();
  }

  /**
   * Normalizes a Lambda {@code FunctionName} request value. {@code aws.function.name} is always the
   * bare function name (account, {@code function:} prefix and {@code :qualifier} suffix stripped),
   * and {@code aws.function.arn} is set only when the value is a full ARN. A partial ARN ({@code
   * account:function:name}) yields the name but no ARN, because its Region and partition are
   * unknown and must not be invented.
   */
  private static void setFunctionIdentity(AgentSpan span, String functionName) {
    if (functionName == null || functionName.isEmpty()) {
      return;
    }
    if (functionName.startsWith("arn:")) {
      // arn:<partition>:lambda:<region>:<account>:function:<name>[:<qualifier>]
      span.setTag(AWS_FUNCTION_ARN, functionName);
    }
    span.setTag(AWS_FUNCTION_NAME, lambdaFunctionName(functionName));
  }

  /** Extracts the bare function name from any accepted {@code FunctionName} form. */
  static String lambdaFunctionName(String functionName) {
    int valueEnd = functionName.length();
    while (valueEnd > 0 && functionName.charAt(valueEnd - 1) == ':') {
      valueEnd--;
    }
    // Leave empty or colon-only input unchanged for the SDK/service to validate.
    if (valueEnd == 0) {
      return functionName;
    }
    int firstColon = functionName.indexOf(':');
    if (firstColon < 0) {
      return functionName;
    }

    int nameStart = 0;
    int partStart = firstColon + 1;
    boolean fullArn = functionName.startsWith("arn:");
    for (int part = 1; part <= 5 && partStart < valueEnd; part++) {
      int partEnd = functionName.indexOf(':', partStart);
      if (partEnd < 0 || partEnd >= valueEnd) {
        break;
      }
      // "function" precedes the name in field 1 of a partial ARN or field 5 of a full ARN.
      if ((part == 1 || (fullArn && part == 5))
          && partEnd - partStart == 8
          && functionName.startsWith("function:", partStart)) {
        nameStart = partEnd + 1;
      }
      partStart = partEnd + 1;
    }
    int nameEnd = functionName.indexOf(':', nameStart);
    return nameEnd < 0
        ? functionName.substring(nameStart)
        : functionName.substring(nameStart, nameEnd);
  }

  public void onSdkResponse(
      final Context context,
      final SdkResponse response,
      final SdkHttpResponse httpResponse,
      final ExecutionAttributes attributes) {

    final AgentSpan span = fromContext(context);
    Config config = Config.get();
    String serviceName = attributes.getAttribute(SdkExecutionAttribute.SERVICE_NAME);

    // Only a successful response proves the asserted ExpectedBucketOwner is the bucket owner.
    String expectedBucketOwner = attributes.getAttribute(EXPECTED_BUCKET_OWNER_ATTRIBUTE);
    if (expectedBucketOwner != null && httpResponse != null && httpResponse.isSuccessful()) {
      setBucketOwner(span, expectedBucketOwner);
    }

    if (config.isCloudResponsePayloadTaggingEnabled()
        && config.isCloudPayloadTaggingEnabledFor(serviceName)) {
      awsPojoToTags(span, ConfigDefaults.DEFAULT_TRACE_CLOUD_PAYLOAD_RESPONSE_TAG, response);
    }

    if (response instanceof AwsResponse) {
      span.setTag(AWS_REQUESTID, ((AwsResponse) response).responseMetadata().requestId());

      final String awsServiceName = attributes.getAttribute(SdkExecutionAttribute.SERVICE_NAME);
      final String awsOperationName = attributes.getAttribute(SdkExecutionAttribute.OPERATION_NAME);
      if (traceConfig().isDataStreamsEnabled()
          && "kinesis".equalsIgnoreCase(awsServiceName)
          && "GetRecords".equals(awsOperationName)) {
        // https://github.com/DataDog/dd-trace-py/blob/864abb6c99e1cb0449904260bac93e8232261f2a/ddtrace/contrib/botocore/patch.py#L350
        String streamArn = attributes.getAttribute(KINESIS_STREAM_ARN_ATTRIBUTE);
        if (null != streamArn) {
          response
              .getValueForField("Records", List.class)
              .ifPresent(recordsRaw -> {
                //noinspection unchecked
                List<SdkPojo> records = (List<SdkPojo>) recordsRaw;
                if (!records.isEmpty()) {
                  DataStreamsTags tags = create("kinesis", INBOUND, streamArn);
                  if (null == kinesisApproximateArrivalTimestampField) {
                    Optional<SdkField<?>> maybeField =
                        records.get(0).sdkFields().stream()
                            .filter(f -> f.locationName().equals("ApproximateArrivalTimestamp"))
                            .findFirst();
                    if (maybeField.isPresent()) {
                      //noinspection unchecked
                      kinesisApproximateArrivalTimestampField =
                          (SdkField<Instant>) maybeField.get();
                    } else {
                      // shouldn't be possible
                      return;
                    }
                  }
                  for (SdkPojo record : records) {
                    Instant arrivalTime =
                        kinesisApproximateArrivalTimestampField.getValueOrDefault(record);
                    AgentDataStreamsMonitoring dataStreamsMonitoring =
                        AgentTracer.get().getDataStreamsMonitoring();
                    PathwayContext pathwayContext = dataStreamsMonitoring.newPathwayContext();
                    pathwayContext.setCheckpoint(
                        create(tags, arrivalTime.toEpochMilli(), 0), dataStreamsMonitoring::add);
                    if (!span.spanContext().getPathwayContext().isStarted()) {
                      span.spanContext().mergePathwayContext(pathwayContext);
                    }
                  }
                }
              });
        }
      }

      if ("s3".equalsIgnoreCase(awsServiceName) && traceConfig().isDataStreamsEnabled()) {
        long responseSize = getResponseContentLength(httpResponse);
        span.setTag(HTTP_RESPONSE_CONTENT_LENGTH, responseSize);

        String key = getSpanTagAsString(span, InstrumentationTags.AWS_OBJECT_KEY);
        String bucket = getSpanTagAsString(span, InstrumentationTags.AWS_BUCKET_NAME);
        String awsOperation = getSpanTagAsString(span, InstrumentationTags.AWS_OPERATION);

        if (key != null && bucket != null && awsOperation != null) {
          if ("GetObject".equalsIgnoreCase(awsOperation)) {
            DataStreamsTags tags = createWithDataset("s3", INBOUND, bucket, key, bucket);
            AgentTracer.get()
                .getDataStreamsMonitoring()
                .setCheckpoint(span, create(tags, 0, responseSize));
          }

          if ("PutObject".equalsIgnoreCase(awsOperation)) {
            Object requestSize = span.getTag(HTTP_REQUEST_CONTENT_LENGTH);
            long payloadSize = 0;
            if (requestSize != null) {
              payloadSize = (long) requestSize;
            }

            DataStreamsTags tags = createWithDataset("s3", OUTBOUND, bucket, key, bucket);
            AgentTracer.get()
                .getDataStreamsMonitoring()
                .setCheckpoint(span, create(tags, 0, payloadSize));
          }
        }
      }
    }
  }

  @Override
  protected String[] instrumentationNames() {
    return new String[] {"aws-sdk"};
  }

  @Override
  protected CharSequence component() {
    return COMPONENT_NAME;
  }

  @Override
  protected String method(final SdkHttpRequest request) {
    return request.method().name();
  }

  @Override
  protected URI url(final SdkHttpRequest request) {
    return request.getUri();
  }

  /** Tags the HTTP status code of a service error, which has no response to read it from. */
  public void onServiceError(final AgentSpan span, final Throwable error) {
    if (error instanceof SdkServiceException) {
      final int status = ((SdkServiceException) error).statusCode();
      if (status > 0) {
        span.setHttpStatusCode(status);
      }
    }
  }

  @Override
  protected int status(final SdkHttpResponse response) {
    return response.statusCode();
  }

  @ParametersAreNonnullByDefault
  @Override
  public void set(SdkHttpRequest.Builder carrier, String key, String value) {
    carrier.putHeader(key, value);
  }

  @Override
  protected String getRequestHeader(SdkHttpRequest request, String headerName) {
    return request.firstMatchingHeader(headerName).orElse(null);
  }

  @Override
  protected String getResponseHeader(SdkHttpResponse response, String headerName) {
    return response.firstMatchingHeader(headerName).orElse(null);
  }

  private void awsPojoToTags(AgentSpan span, String tagsPrefix, Object pojo) {
    Collection<PayloadTagsData.PathAndValue> payloadTagsData = new ArrayList<>();
    List<Object> path = new ArrayList<>();
    collectPayloadTagsData(payloadTagsData, path, pojo);
    span.setTag(
        tagsPrefix,
        new PayloadTagsData(payloadTagsData.toArray(new PayloadTagsData.PathAndValue[0])));
  }

  private void collectPayloadTagsData(
      Collection<PayloadTagsData.PathAndValue> payloadTagsData, List<Object> path, Object object) {
    if (object instanceof SdkPojo) {
      SdkPojo pojo = (SdkPojo) object;
      for (SdkField<?> field : pojo.sdkFields()) {
        Object val = field.getValueOrDefault(pojo);
        path.add(field.locationName());
        collectPayloadTagsData(payloadTagsData, path, val);
        path.remove(path.size() - 1);
      }
    } else if (object instanceof Collection) {
      int index = 0;
      for (Object value : (Collection<?>) object) {
        path.add(index);
        collectPayloadTagsData(payloadTagsData, path, value);
        path.remove(path.size() - 1);
        index++;
      }
    } else if (object instanceof Map) {
      Map<?, ?> map = (Map<?, ?>) object;
      for (Map.Entry<?, ?> entry : map.entrySet()) {
        path.add(entry.getKey().toString());
        collectPayloadTagsData(payloadTagsData, path, entry.getValue());
        path.remove(path.size() - 1);
      }
    } else if (object instanceof SdkBytes) {
      SdkBytes bytes = (SdkBytes) object;
      payloadTagsData.add(new PayloadTagsData.PathAndValue(path.toArray(), bytes.asInputStream()));
    } else if (object != null) {
      payloadTagsData.add(new PayloadTagsData.PathAndValue(path.toArray(), object));
    }
  }
}
