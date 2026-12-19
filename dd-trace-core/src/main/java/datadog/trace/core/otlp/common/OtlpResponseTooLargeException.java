package datadog.trace.core.otlp.common;

import java.io.IOException;

/**
 * A successful OTLP export response over {@link OtlpPartialSuccess#MAX_BODY_BYTES}, after any
 * decompression. OTLP makes it a non-retryable error: whether the receiver accepted the data is
 * unknown.
 */
public final class OtlpResponseTooLargeException extends IOException {
  public OtlpResponseTooLargeException(String message) {
    super(message);
  }
}
