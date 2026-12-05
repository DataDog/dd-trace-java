package datadog.trace.instrumentation.spark;

import datadog.trace.api.DDTraceId;
import datadog.trace.api.datastreams.PathwayContext;
import datadog.trace.api.sampling.PrioritySampling;
import datadog.trace.bootstrap.instrumentation.api.AgentSpanContext;
import datadog.trace.bootstrap.instrumentation.api.AgentTraceCollector;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import datadog.trace.config.inversion.ConfigHelper;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import org.apache.spark.SparkConf;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class EmrServerlessContext implements AgentSpanContext {
  private static final Logger log = LoggerFactory.getLogger(EmrServerlessContext.class);
  private static final Pattern ACCOUNT = Pattern.compile("[0-9]{12}");
  private static final Pattern REGION = Pattern.compile("[a-z0-9-]+");
  private static final Pattern ID = Pattern.compile("[0-9a-z]+");
  private static final Pattern ATTEMPT = Pattern.compile("[1-9][0-9]*");

  private final String accountId;
  private final String region;
  private final String applicationId;
  private final String jobRunId;
  private final String attempt;
  private final DDTraceId traceId;
  private final long spanId;

  public static Optional<EmrServerlessContext> from(SparkConf conf, String appId) {
    if (!"custom:emr-serverless".equals(conf.get("spark.master", null))) {
      return Optional.empty();
    }

    String accountId = ConfigHelper.env("SERVERLESS_EMR_CUSTOMER_ACCOUNT_ID");
    String region = ConfigHelper.env("AWS_REGION");
    String applicationId = ConfigHelper.env("SERVERLESS_EMR_VIRTUAL_CLUSTER_ID");
    String jobRunId = ConfigHelper.env("SERVERLESS_EMR_JOB_ID");
    String attempt = ConfigHelper.env("SERVERLESS_EMR_ATTEMPT_ID");

    if (accountId == null
        || region == null
        || applicationId == null
        || jobRunId == null
        || attempt == null
        || !ACCOUNT.matcher(accountId).matches()
        || !REGION.matcher(region).matches()
        || !ID.matcher(applicationId).matches()
        || !ID.matcher(jobRunId).matches()
        || !ATTEMPT.matcher(attempt).matches()
        || !jobRunId.equals(appId)) {
      return Optional.empty();
    }

    String key = accountId + ":" + region + ":" + applicationId + ":" + jobRunId + ":" + attempt;
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-1");
      long traceId =
          ByteBuffer.wrap(
                  digest.digest(
                      ("emr-serverless:v1:trace:" + key).getBytes(StandardCharsets.UTF_8)))
              .getLong();
      long spanId =
          ByteBuffer.wrap(
                  digest.digest(("emr-serverless:v1:job:" + key).getBytes(StandardCharsets.UTF_8)))
              .getLong();
      if (traceId != 0 && spanId != 0) {
        return Optional.of(
            new EmrServerlessContext(
                accountId,
                region,
                applicationId,
                jobRunId,
                attempt,
                DDTraceId.from(traceId),
                spanId));
      }
    } catch (NoSuchAlgorithmException e) {
      log.debug("Unable to create EMR Serverless context", e);
    }
    return Optional.empty();
  }

  private EmrServerlessContext(
      String accountId,
      String region,
      String applicationId,
      String jobRunId,
      String attempt,
      DDTraceId traceId,
      long spanId) {
    this.accountId = accountId;
    this.region = region;
    this.applicationId = applicationId;
    this.jobRunId = jobRunId;
    this.attempt = attempt;
    this.traceId = traceId;
    this.spanId = spanId;
  }

  public String getAccountId() {
    return accountId;
  }

  public String getRegion() {
    return region;
  }

  public String getApplicationId() {
    return applicationId;
  }

  public String getJobRunId() {
    return jobRunId;
  }

  public String getAttempt() {
    return attempt;
  }

  @Override
  public DDTraceId getTraceId() {
    return traceId;
  }

  @Override
  public long getSpanId() {
    return spanId;
  }

  @Override
  public AgentTraceCollector getTraceCollector() {
    return AgentTracer.NoopAgentTraceCollector.INSTANCE;
  }

  @Override
  public int getSamplingPriority() {
    return PrioritySampling.UNSET;
  }

  @Override
  public Iterable<Map.Entry<String, String>> baggageItems() {
    return Collections.emptyList();
  }

  @Override
  public PathwayContext getPathwayContext() {
    return null;
  }

  @Override
  public boolean isRemote() {
    return false;
  }
}
