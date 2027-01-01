package datadog.trace.instrumentation.jackson_3.core;

import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.named;
import static datadog.trace.agent.tooling.bytebuddy.matcher.NameMatchers.namedOneOf;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.isPublic;
import static net.bytebuddy.matcher.ElementMatchers.returns;

import com.google.auto.service.AutoService;
import datadog.trace.agent.tooling.Instrumenter;
import datadog.trace.agent.tooling.InstrumenterModule;
import datadog.trace.api.iast.InstrumentationBridge;
import datadog.trace.api.iast.Propagation;
import datadog.trace.api.iast.propagation.PropagationModule;
import net.bytebuddy.asm.Advice;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.util.TokenBuffer;

/** Propagates taint from a Jackson 3 {@link TokenBuffer} to the parsers reading it back. */
@AutoService(InstrumenterModule.class)
public class TokenBufferInstrumentation extends InstrumenterModule.Iast
    implements Instrumenter.ForSingleType, Instrumenter.HasMethodAdvice {

  public TokenBufferInstrumentation() {
    super("jackson", "jackson-3");
  }

  @Override
  public String instrumentedType() {
    return "tools.jackson.databind.util.TokenBuffer";
  }

  @Override
  public void methodAdvice(MethodTransformer transformer) {
    transformer.applyAdvice(
        isMethod()
            .and(namedOneOf("asParser", "asParserOnFirstToken"))
            .and(isPublic())
            .and(returns(named("tools.jackson.core.JsonParser"))),
        TokenBufferInstrumentation.class.getName() + "$AsParserAdvice");
  }

  public static class AsParserAdvice {

    @Advice.OnMethodExit(suppress = Throwable.class)
    @Propagation
    public static void onExit(
        @Advice.This final TokenBuffer tokenBuffer, @Advice.Return final JsonParser parser) {
      final PropagationModule module = InstrumentationBridge.PROPAGATION;
      if (module != null) {
        module.taintObjectIfTainted(parser, tokenBuffer);
      }
    }
  }
}
