package datadog.trace.instrumentation.jackson_3.core;

import static datadog.trace.agent.tooling.bytebuddy.matcher.HierarchyMatchers.declaresMethod;
import static datadog.trace.agent.tooling.bytebuddy.matcher.HierarchyMatchers.extendsClass;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.namedNoneOf;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.namedOneOf;
import static java.util.Collections.singletonMap;
import static net.bytebuddy.matcher.ElementMatchers.isPublic;
import static net.bytebuddy.matcher.ElementMatchers.returns;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;
import static net.bytebuddy.matcher.ElementMatchers.takesNoArguments;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.api.iast.Propagation;
import datadog.trace.bootstrap.ContextStore;
import datadog.trace.bootstrap.InstrumentationContext;
import datadog.trace.bootstrap.instrumentation.iast.NamedContext;
import java.util.Map;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.json.JsonParser3Helper;
import tools.jackson.core.json.UTF8StreamJsonParser;

/**
 * Taints the property names and string values read from a tainted Jackson 3 parser.
 *
 * <p>Jackson 3 renamed the Jackson 2 accessors ({@code getText} to {@code getString}, {@code
 * getCurrentName} to {@code currentName}, {@code nextFieldName} to {@code nextName}) and binds bean
 * properties through {@code nextNameMatch}/{@code currentNameMatch}, which return an index instead
 * of the name.
 */
@AutoService(InstrumenterModule.class)
public class JsonParserInstrumentation extends InstrumenterModule.Iast
    implements Instrumenter.ForTypeHierarchy, Instrumenter.HasMethodAdvice {

  static final String TARGET_TYPE = "tools.jackson.core.JsonParser";

  public JsonParserInstrumentation() {
    super("jackson", "jackson-3");
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    final String className = JsonParserInstrumentation.class.getName();
    transformer.applyAdvice(
        namedOneOf("getString", "getValueAsString")
            .and(isPublic())
            .and(takesNoArguments())
            .and(returns(String.class)),
        className + "$TextAdvice");
    transformer.applyAdvice(
        namedOneOf("currentName", "nextName")
            .and(isPublic())
            .and(takesNoArguments())
            .and(returns(String.class)),
        className + "$NameAdvice");
    transformer.applyAdvice(
        namedOneOf("nextNameMatch", "currentNameMatch")
            .and(isPublic())
            .and(takesArguments(1))
            .and(returns(int.class)),
        className + "$NameMatchAdvice");
  }

  @Override
  public String hierarchyMarkerType() {
    return TARGET_TYPE;
  }

  @Override
  public ElementMatcher<TypeDescription> hierarchyMatcher() {
    return declaresMethod(
            namedOneOf(
                "getString",
                "getValueAsString",
                "currentName",
                "nextName",
                "nextNameMatch",
                "currentNameMatch"))
        .and(
            extendsClass(named(hierarchyMarkerType()))
                .and(namedNoneOf(TARGET_TYPE, "tools.jackson.core.base.ParserMinimalBase")));
  }

  @Override
  public Map<String, String> contextStore() {
    return singletonMap(TARGET_TYPE, "datadog.trace.bootstrap.instrumentation.iast.NamedContext");
  }

  public static class TextAdvice {

    @Advice.OnMethodExit(suppress = Throwable.class)
    @Propagation
    public static void onExit(@Advice.This JsonParser jsonParser, @Advice.Return String result) {
      if (jsonParser != null && result != null) {
        final ContextStore<JsonParser, NamedContext> store =
            InstrumentationContext.get(JsonParser.class, NamedContext.class);
        final NamedContext context = NamedContext.getOrCreate(store, jsonParser);
        final JsonToken current = jsonParser.currentToken();
        if (current == JsonToken.PROPERTY_NAME) {
          context.taintName(result);
        } else if (current == JsonToken.VALUE_STRING) {
          context.taintValue(result);
        }
      }
    }
  }

  public static class NameAdvice {

    @Advice.OnMethodExit(suppress = Throwable.class)
    @Propagation
    public static void onExit(@Advice.This JsonParser jsonParser, @Advice.Return String result) {
      if (jsonParser != null
          && result != null
          && jsonParser.currentToken() == JsonToken.PROPERTY_NAME) {
        final ContextStore<JsonParser, NamedContext> store =
            InstrumentationContext.get(JsonParser.class, NamedContext.class);
        final NamedContext context = NamedContext.getOrCreate(store, jsonParser);
        // interned names are shared across parsers and must not be tainted
        if (jsonParser instanceof UTF8StreamJsonParser
            && JsonParser3Helper.fetchInterner((UTF8StreamJsonParser) jsonParser)) {
          context.setCurrentName(result);
          return;
        }
        context.taintName(result);
      }
    }
  }

  /**
   * Bean deserialization matches property names without returning them, so read the matched name
   * through {@code currentName()}, which {@link NameAdvice} records as the name of the values that
   * follow.
   */
  public static class NameMatchAdvice {

    @Advice.OnMethodExit(suppress = Throwable.class)
    @Propagation
    public static void onExit(@Advice.This JsonParser jsonParser) {
      if (jsonParser != null && jsonParser.currentToken() == JsonToken.PROPERTY_NAME) {
        jsonParser.currentName();
      }
    }
  }
}
