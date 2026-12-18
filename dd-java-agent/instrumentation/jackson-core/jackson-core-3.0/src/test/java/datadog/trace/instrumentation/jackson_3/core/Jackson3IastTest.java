package datadog.trace.instrumentation.jackson_3.core;

import static datadog.trace.api.config.IastConfig.IAST_ENABLED;
import static datadog.trace.api.iast.VulnerabilityMarks.NOT_MARKED;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyByte;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import datadog.trace.agent.test.AbstractInstrumentationTest;
import datadog.trace.api.iast.IastContext;
import datadog.trace.api.iast.InstrumentationBridge;
import datadog.trace.api.iast.SourceTypes;
import datadog.trace.api.iast.Taintable;
import datadog.trace.api.iast.propagation.PropagationModule;
import datadog.trace.test.junit.utils.config.WithConfig;
import java.io.ByteArrayInputStream;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.invocation.Invocation;
import tools.jackson.core.JsonParser;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.TokenStreamFactory;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.util.TokenBuffer;

@WithConfig(key = IAST_ENABLED, value = "true")
class Jackson3IastTest extends AbstractInstrumentationTest {

  private static final String JSON =
      "{\"root\":\"root_value\",\"nested\":{\"nested_array\":[\"array_0\",\"array_1\"]}}";

  private static final SourceImpl SOURCE = new SourceImpl(SourceTypes.REQUEST_BODY, "body", JSON);

  private final ObjectMapper mapper = JsonMapper.builder().build();

  @AfterEach
  void resetIastModule() {
    InstrumentationBridge.PROPAGATION = null;
  }

  @Test
  void readMapFromStringTaintsNamesAndValues() {
    PropagationModule module = mock(PropagationModule.class);
    InstrumentationBridge.registerIastModule(module);
    when(module.findSource(any())).thenReturn(SOURCE);

    Map<?, ?> result = mapper.readValue(JSON, Map.class);

    assertEquals("root_value", result.get("root"));
    assertTainted(module, "root_value", "root");
    assertTainted(module, "array_0", "nested_array");
    assertTainted(module, "array_1", "nested_array");
    assertTainted(module, "root", "root");
    assertTainted(module, "nested", "nested");
    assertTainted(module, "nested_array", "nested_array");
  }

  @Test
  void readMapFromStreamTaintsValues() {
    PropagationModule module = mock(PropagationModule.class);
    InstrumentationBridge.registerIastModule(module);
    when(module.findSource(any())).thenReturn(SOURCE);

    Map<?, ?> result = mapper.readValue(new ByteArrayInputStream(JSON.getBytes(UTF_8)), Map.class);

    assertEquals("root_value", result.get("root"));
    assertTainted(module, "root_value", "root");
    assertTainted(module, "array_0", "nested_array");
    assertTainted(module, "array_1", "nested_array");
  }

  @Test
  void internedPropertyNamesAreNotTainted() {
    PropagationModule module = mock(PropagationModule.class);
    InstrumentationBridge.registerIastModule(module);
    when(module.findSource(any())).thenReturn(SOURCE);
    ObjectMapper internMapper =
        JsonMapper.builder(
                JsonFactory.builder()
                    .enable(TokenStreamFactory.Feature.INTERN_PROPERTY_NAMES)
                    .build())
            .build();

    internMapper.readValue(new ByteArrayInputStream(JSON.getBytes(UTF_8)), Map.class);

    Map<String, String> tainted = taintedStrings(module);
    assertFalse(tainted.containsKey("root"), () -> "interned name tainted: " + tainted);
    assertTainted(module, "root_value", "root");
    assertTainted(module, "array_0", "nested_array");
  }

  @Test
  void readStringListTaintsItems() {
    PropagationModule module = mock(PropagationModule.class);
    InstrumentationBridge.registerIastModule(module);
    when(module.findSource(any())).thenReturn(SOURCE);

    ListBean bean = mapper.readValue("{\"items\":[\"item_0\",\"item_1\"]}", ListBean.class);

    assertEquals("item_0", bean.items.get(0));
    assertTainted(module, "item_0", "items");
  }

  @Test
  void readMapFromReaderTaintsValues() {
    PropagationModule module = mock(PropagationModule.class);
    InstrumentationBridge.registerIastModule(module);
    when(module.findSource(any())).thenReturn(SOURCE);

    mapper.readValue(new StringReader(JSON), Map.class);

    assertTainted(module, "root_value", "root");
    assertTainted(module, "array_0", "nested_array");
  }

  @Test
  void readTreeTaintsValues() {
    PropagationModule module = mock(PropagationModule.class);
    InstrumentationBridge.registerIastModule(module);
    when(module.findSource(any())).thenReturn(SOURCE);

    mapper.treeToValue(mapper.readTree(JSON), Map.class);

    assertTainted(module, "root_value", "root");
    assertTainted(module, "array_0", "nested_array");
  }

  @Test
  void readBeanTaintsValuesWithPropertyName() {
    PropagationModule module = mock(PropagationModule.class);
    InstrumentationBridge.registerIastModule(module);
    when(module.findSource(any())).thenReturn(SOURCE);

    Bean bean = mapper.readValue("{\"name\":\"bean_name\",\"value\":\"bean_value\"}", Bean.class);

    assertEquals("bean_name", bean.name);
    assertTainted(module, "bean_name", "name");
    assertTainted(module, "bean_value", "value");
  }

  @Test
  void untaintedInputIsNotPropagated() {
    PropagationModule module = mock(PropagationModule.class);
    InstrumentationBridge.registerIastModule(module);
    when(module.findSource(any())).thenReturn(null);

    Map<?, ?> result = mapper.readValue(JSON, Map.class);

    assertEquals("root_value", result.get("root"));
    assertTrue(taintedStrings(module).isEmpty());
  }

  @Test
  void createParserFromStringPropagatesTaint() {
    PropagationModule module = mock(PropagationModule.class);
    InstrumentationBridge.registerIastModule(module);
    JsonParser parser = new JsonFactory().createParser(ObjectReadContext.empty(), JSON);

    assertNotNull(parser);
    verify(module).taintObjectIfTainted(same(parser), same(JSON));
  }

  @Test
  void createParserFromByteRangePropagatesTaint() {
    PropagationModule module = mock(PropagationModule.class);
    InstrumentationBridge.registerIastModule(module);
    byte[] bytes = JSON.getBytes(UTF_8);

    JsonParser parser = new JsonFactory().createParser(ObjectReadContext.empty(), bytes, 1, 10);

    assertNotNull(parser);
    verify(module)
        .taintObjectIfRangeTainted(
            same(parser), same(bytes), eq(1), eq(10), eq(false), eq(NOT_MARKED));
  }

  @Test
  void createParserWithoutContextPropagatesTaint() {
    PropagationModule module = mock(PropagationModule.class);
    InstrumentationBridge.registerIastModule(module);
    byte[] bytes = JSON.getBytes(UTF_8);
    ByteArrayInputStream input = new ByteArrayInputStream(bytes);

    JsonParser parser = new JsonFactory().createParser(input);

    assertNotNull(parser);
    verify(module).taintObjectIfTainted(same(parser), same(input));
    verify(module, never())
        .taintObjectIfRangeTainted(any(), any(), anyInt(), anyInt(), eq(false), anyInt());
  }

  @Test
  void tokenBufferParserPropagatesTaint() {
    PropagationModule module = mock(PropagationModule.class);
    InstrumentationBridge.registerIastModule(module);
    TokenBuffer buffer = TokenBuffer.forGeneration();
    buffer.writeString("value");

    JsonParser parser = buffer.asParser();

    // asParser() delegates to asParser(ObjectReadContext), both instrumented
    verify(module, atLeastOnce()).taintObjectIfTainted(same(parser), same(buffer));
  }

  private static void assertTainted(Object mock, String value, String name) {
    Map<String, String> tainted = taintedStrings(mock);
    assertTrue(tainted.containsKey(value), () -> value + " not tainted, tainted=" + tainted);
    assertEquals(name, tainted.get(value), () -> "unexpected name for " + value);
    verify((PropagationModule) mock, atLeastOnce())
        .taintString((IastContext) any(), eq(value), anyByte(), eq(name), eq(SOURCE.getValue()));
  }

  /** Strings passed to taintString(ctx, value, origin, name, sourceValue), keyed by value. */
  private static Map<String, String> taintedStrings(Object mock) {
    Map<String, String> result = new LinkedHashMap<>();
    List<Invocation> invocations = new ArrayList<>(mockingDetails(mock).getInvocations());
    for (Invocation invocation : invocations) {
      Object[] args = invocation.getArguments();
      if ("taintString".equals(invocation.getMethod().getName()) && args.length == 5) {
        result.put((String) args[1], args[3] == null ? null : args[3].toString());
      }
    }
    return result;
  }

  static class ListBean {
    public List<String> items;
  }

  static class Bean {
    public String name;
    public String value;
  }

  private static final class SourceImpl implements Taintable.Source {
    private final byte origin;
    private final String name;
    private final String value;

    SourceImpl(byte origin, String name, String value) {
      this.origin = origin;
      this.name = name;
      this.value = value;
    }

    @Override
    public byte getOrigin() {
      return origin;
    }

    @Override
    public String getName() {
      return name;
    }

    @Override
    public String getValue() {
      return value;
    }
  }
}
