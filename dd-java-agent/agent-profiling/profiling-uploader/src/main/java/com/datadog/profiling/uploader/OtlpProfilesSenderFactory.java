package com.datadog.profiling.uploader;

import static datadog.trace.api.ConfigDefaults.DEFAULT_OTLP_GRPC_PROFILES_ENDPOINT;
import static datadog.trace.api.ConfigDefaults.DEFAULT_OTLP_HTTP_PROFILES_ENDPOINT;

import datadog.trace.api.Config;
import datadog.trace.core.otlp.common.OtlpGrpcSender;
import datadog.trace.core.otlp.common.OtlpHttpSender;
import datadog.trace.core.otlp.common.OtlpSender;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

// mirrors OtlpMetricsSenderFactory and OtlpLogsService
final class OtlpProfilesSenderFactory {
  private static final Logger log = LoggerFactory.getLogger(OtlpProfilesSenderFactory.class);

  private OtlpProfilesSenderFactory() {}

  static OtlpSender create(Config config) {
    switch (config.getOtlpProfilesProtocol()) {
      case GRPC:
        return new OtlpGrpcSender(
            config.getOtlpProfilesEndpoint(),
            "/" + DEFAULT_OTLP_GRPC_PROFILES_ENDPOINT,
            config.getOtlpProfilesHeaders(),
            config.getOtlpProfilesTimeout(),
            config.getOtlpProfilesCompression());
      case HTTP_PROTOBUF:
        return new OtlpHttpSender(
            config.getOtlpProfilesEndpoint(),
            "/" + DEFAULT_OTLP_HTTP_PROFILES_ENDPOINT,
            config.getOtlpProfilesHeaders(),
            config.getOtlpProfilesTimeout(),
            config.getOtlpProfilesCompression());
      case HTTP_JSON:
        // fail fast like the default branch — a silent downgrade ships payloads with a content
        // type and serialization the operator did not request
        throw new IllegalStateException(
            "Unsupported OTLP profiles protocol: " + config.getOtlpProfilesProtocol());
      default:
        // fail fast instead of returning a sender that NPEs at first upload
        throw new IllegalStateException(
            "Unsupported OTLP profiles protocol: " + config.getOtlpProfilesProtocol());
    }
  }
}
