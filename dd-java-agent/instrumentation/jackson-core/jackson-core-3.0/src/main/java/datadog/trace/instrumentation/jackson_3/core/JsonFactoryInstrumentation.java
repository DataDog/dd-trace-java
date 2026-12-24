package datadog.trace.instrumentation.jackson_3.core;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.api.iast.VulnerabilityMarks.NOT_MARKED;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.isPublic;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.api.iast.InstrumentationBridge;
import datadog.trace.api.iast.Propagation;
import datadog.trace.api.iast.propagation.PropagationModule;
import java.io.InputStream;
import java.io.Reader;
import net.bytebuddy.asm.Advice;

/**
 * Propagates taint from the parser input to the parser created by Jackson 3 textual factories (e.g.
 * {@code tools.jackson.core.json.JsonFactory}). The context-less {@code createParser} overloads
 * delegate to the {@code ObjectReadContext} ones instrumented here.
 */
@AutoService(InstrumenterModule.class)
public class JsonFactoryInstrumentation extends InstrumenterModule.Iast
    implements Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {

  private static final String OBJECT_READ_CONTEXT = "tools.jackson.core.ObjectReadContext";

  public JsonFactoryInstrumentation() {
    super("jackson", "jackson-3");
  }

  @Override
  public String instrumentedType() {
    return "tools.jackson.core.base.TextualTSFactory";
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        named("createParser")
            .and(isMethod())
            .and(isPublic())
            .and(takesArguments(2))
            .and(takesArgument(0, named(OBJECT_READ_CONTEXT)))
            .and(
                takesArgument(1, String.class)
                    .or(takesArgument(1, InputStream.class))
                    .or(takesArgument(1, Reader.class))),
        JsonFactoryInstrumentation.class.getName() + "$CreateParserAdvice");
    transformer.applyAdvice(
        named("createParser")
            .and(isMethod())
            .and(isPublic())
            .and(takesArguments(4))
            .and(takesArgument(0, named(OBJECT_READ_CONTEXT)))
            .and(takesArgument(1, byte[].class))
            .and(takesArgument(2, int.class))
            .and(takesArgument(3, int.class)),
        JsonFactoryInstrumentation.class.getName() + "$CreateParserRangeAdvice");
  }

  public static class CreateParserAdvice {

    @Advice.OnMethodExit(suppress = Throwable.class)
    @Propagation
    public static void onExit(
        @Advice.Argument(1) final Object input, @Advice.Return final Object parser) {
      if (input != null) {
        final PropagationModule propagation = InstrumentationBridge.PROPAGATION;
        if (propagation != null) {
          propagation.taintObjectIfTainted(parser, input);
        }
      }
    }
  }

  public static class CreateParserRangeAdvice {

    @Advice.OnMethodExit(suppress = Throwable.class)
    @Propagation
    public static void onExit(
        @Advice.Argument(1) final byte[] input,
        @Advice.Argument(2) final int offset,
        @Advice.Argument(3) final int length,
        @Advice.Return final Object parser) {
      if (input != null && length > 0) {
        final PropagationModule propagation = InstrumentationBridge.PROPAGATION;
        if (propagation != null) {
          propagation.taintObjectIfRangeTainted(parser, input, offset, length, false, NOT_MARKED);
        }
      }
    }
  }
}
