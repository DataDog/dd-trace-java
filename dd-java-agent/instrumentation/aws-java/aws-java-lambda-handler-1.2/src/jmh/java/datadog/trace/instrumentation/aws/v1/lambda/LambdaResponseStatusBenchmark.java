package datadog.trace.instrumentation.aws.v1.lambda;

import static java.util.concurrent.TimeUnit.MICROSECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;

import datadog.context.Context;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

/** Measures response inspection in isolation; run with {@code -Pjmh.profilers=gc}. */
@State(Scope.Thread)
@Warmup(iterations = 2, time = 1, timeUnit = SECONDS)
@Measurement(iterations = 5, time = 1, timeUnit = SECONDS)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(MICROSECONDS)
@Fork(
    value = 1,
    jvmArgsAppend = {"-Xms256m", "-Xmx512m"})
public class LambdaResponseStatusBenchmark {
  @Param({"missing", "first", "last", "unsupportedArray", "unsupportedObject"})
  String scenario;

  @Param({"1024", "1048576"})
  int bodySize;

  private LambdaInvocationHelper invocation;
  private Method recordResponseStatus;
  private Object[] arguments;
  private Object status;

  @Setup
  public void setUp() throws Exception {
    AgentSpan span =
        (AgentSpan)
            Proxy.newProxyInstance(
                AgentSpan.class.getClassLoader(),
                new Class<?>[] {AgentSpan.class},
                (proxy, method, args) -> {
                  if ("setTag".equals(method.getName())) {
                    status = args[1];
                  }
                  return proxy;
                });
    Constructor<LambdaInvocationHelper> constructor =
        LambdaInvocationHelper.class.getDeclaredConstructor(
            AgentTracer.TracerAPI.class, AgentSpan.class, Context.class, String.class);
    constructor.setAccessible(true);
    invocation = constructor.newInstance(null, span, null, "benchmark");
    recordResponseStatus =
        LambdaInvocationHelper.class.getDeclaredMethod("recordResponseStatus", Object.class);
    recordResponseStatus.setAccessible(true);

    StringBuilder json = new StringBuilder(bodySize + 100);
    json.append('{');
    boolean unsupportedArray = "unsupportedArray".equals(scenario);
    boolean unsupportedObject = "unsupportedObject".equals(scenario);
    if ("first".equals(scenario) || unsupportedArray || unsupportedObject) {
      json.append("\"statusCode\":503,");
    }
    if (unsupportedArray) {
      json.append("\"statusCode\":[");
    } else if (unsupportedObject) {
      json.append("\"statusCode\":{\"records\":[");
    } else {
      json.append("\"records\":[");
    }
    String record = "{\"id\":7,\"name\":\"abcdefghijklmno\",\"active\":true}";
    while (json.length() < bodySize) {
      if (json.charAt(json.length() - 1) != '[') {
        json.append(',');
      }
      json.append(record);
    }
    json.append(']');
    if (unsupportedObject) {
      json.append('}');
    }
    if ("last".equals(scenario)) {
      json.append(",\"statusCode\":503");
    }
    json.append('}');
    byte[] bytes = json.toString().getBytes(StandardCharsets.UTF_8);
    ByteArrayOutputStream response = new ByteArrayOutputStream(bytes.length);
    response.write(bytes);
    arguments = new Object[] {response};
    recordResponseStatus.invoke(invocation, arguments);
    boolean hasStatus = "first".equals(scenario) || "last".equals(scenario);
    if (hasStatus ? !"503".equals(status) : status != null) {
      throw new IllegalStateException("Benchmark response status was not inspected");
    }
  }

  @Benchmark
  public Object recordResponseStatus() throws Exception {
    recordResponseStatus.invoke(invocation, arguments);
    return status;
  }
}
