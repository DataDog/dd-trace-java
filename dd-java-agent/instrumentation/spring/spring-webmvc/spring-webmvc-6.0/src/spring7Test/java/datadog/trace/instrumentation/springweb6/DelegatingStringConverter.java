package datadog.trace.instrumentation.springweb6;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.HttpOutputMessage;
import org.springframework.http.MediaType;
import org.springframework.http.converter.AbstractHttpMessageConverter;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.util.StreamUtils;

/**
 * Custom converter that validates a JSON body by parsing it with the Jackson 3 converter, then
 * returns the raw text.
 *
 * <p>Excluded from test scanning in the build: JUnit discovery loads every scanned class, which
 * would load {@link AbstractHttpMessageConverter} before the agent is installed.
 */
final class DelegatingStringConverter extends AbstractHttpMessageConverter<String> {
  private final JacksonJsonHttpMessageConverter delegate = new JacksonJsonHttpMessageConverter();

  DelegatingStringConverter() {
    super(MediaType.APPLICATION_JSON);
  }

  @Override
  protected boolean supports(Class<?> clazz) {
    return String.class == clazz;
  }

  @Override
  protected String readInternal(Class<? extends String> clazz, HttpInputMessage inputMessage)
      throws IOException {
    String raw = StreamUtils.copyToString(inputMessage.getBody(), StandardCharsets.UTF_8);
    delegate.read(Map.class, Spring7ConverterCalls.jsonInput(raw));
    return raw;
  }

  @Override
  protected void writeInternal(String body, HttpOutputMessage outputMessage) throws IOException {
    StreamUtils.copy(body, StandardCharsets.UTF_8, outputMessage.getBody());
  }
}
