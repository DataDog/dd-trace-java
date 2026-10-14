package com.datadog.profiling.uploader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.lenient;

import datadog.trace.api.Config;
import datadog.trace.api.config.OtlpConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
public class OtlpProfilesSenderFactoryTest {

  @Mock private Config config;

  private void mockEndpoint() {
    lenient().when(config.getOtlpProfilesEndpoint()).thenReturn("http://localhost:4318");
    lenient().when(config.getOtlpProfilesHeaders()).thenReturn(java.util.Collections.emptyMap());
    lenient().when(config.getOtlpProfilesTimeout()).thenReturn(10);
    lenient().when(config.getOtlpProfilesCompression()).thenReturn(OtlpConfig.Compression.NONE);
  }

  @Test
  public void httpProtobufProtocolCreatesHttpSender() {
    mockEndpoint();
    whenOtlpProfilesProtocol(OtlpConfig.Protocol.HTTP_PROTOBUF);

    assertInstanceOf(
        datadog.trace.core.otlp.common.OtlpHttpSender.class,
        OtlpProfilesSenderFactory.create(config));
  }

  @Test
  public void grpcProtocolCreatesGrpcSender() {
    mockEndpoint();
    whenOtlpProfilesProtocol(OtlpConfig.Protocol.GRPC);

    assertInstanceOf(
        datadog.trace.core.otlp.common.OtlpGrpcSender.class,
        OtlpProfilesSenderFactory.create(config));
  }

  @Test
  public void httpJsonProtocolIsRejected() {
    mockEndpoint();
    whenOtlpProfilesProtocol(OtlpConfig.Protocol.HTTP_JSON);

    IllegalStateException e =
        assertThrows(IllegalStateException.class, () -> OtlpProfilesSenderFactory.create(config));
    assertEquals(
        "Unsupported OTLP profiles protocol: " + OtlpConfig.Protocol.HTTP_JSON, e.getMessage());
  }

  private void whenOtlpProfilesProtocol(OtlpConfig.Protocol protocol) {
    lenient().when(config.getOtlpProfilesProtocol()).thenReturn(protocol);
  }
}
