package com.datadog.iast.securitycontrol;

import static com.datadog.iast.taint.TaintUtils.addFromTaintFormat;
import static datadog.trace.api.iast.VulnerabilityMarks.CUSTOM_SECURITY_CONTROL_MARK;
import static datadog.trace.api.iast.VulnerabilityMarks.XSS_MARK;
import static datadog.trace.api.iast.telemetry.IastMetric.SUPPRESSED_VULNERABILITIES;
import static java.util.Arrays.asList;
import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import com.datadog.iast.IastModuleImplJavaTestBase;
import com.datadog.iast.model.MarksConverter;
import com.datadog.iast.sink.XssModuleImpl;
import datadog.trace.api.iast.InstrumentationBridge;
import datadog.trace.api.iast.VulnerabilityTypes;
import datadog.trace.api.iast.propagation.PropagationModule;
import datadog.trace.api.iast.securitycontrol.SecurityControl;
import datadog.trace.api.iast.securitycontrol.SecurityControlFormatter;
import datadog.trace.api.iast.telemetry.IastMetricCollector;
import foo.bar.securitycontrol.SecurityControlStaticTestSuite;
import foo.bar.securitycontrol.SecurityControlTestSuite;
import java.lang.instrument.Instrumentation;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.converter.ConvertWith;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.tabletest.junit.TableTest;

class IastSecurityControlTransformerForkedTest extends IastModuleImplJavaTestBase {
  // static methods
  private static final String STATIC_SANITIZER =
      "SANITIZER:XSS:foo.bar.securitycontrol.SecurityControlStaticTestSuite:sanitize";
  private static final String STATIC_SANITIZE_VALIDATE_OBJECT =
      "SANITIZER:XSS:foo.bar.securitycontrol.SecurityControlStaticTestSuite:sanitizeObject";
  private static final String STATIC_SANITIZE_INPUTS =
      "SANITIZER:XSS:foo.bar.securitycontrol.SecurityControlStaticTestSuite:sanitizeInputs";
  private static final String STATIC_SANITIZE_MANY_INPUTS =
      "SANITIZER:XSS:foo.bar.securitycontrol.SecurityControlStaticTestSuite:sanitizeManyInputs";
  private static final String STATIC_SANITIZE_INT =
      "SANITIZER:XSS:foo.bar.securitycontrol.SecurityControlStaticTestSuite:sanitizeInt";
  private static final String STATIC_SANITIZE_LONG =
      "SANITIZER:XSS:foo.bar.securitycontrol.SecurityControlStaticTestSuite:sanitizeLong";
  private static final String STATIC_INPUT_VALIDATOR_VALIDATE_ALL =
      "INPUT_VALIDATOR:XSS:foo.bar.securitycontrol.SecurityControlStaticTestSuite:validateAll";
  private static final String STATIC_INPUT_VALIDATOR_VALIDATE_OVERLOADED =
      "INPUT_VALIDATOR:XSS:foo.bar.securitycontrol.SecurityControlStaticTestSuite:"
      + "validate:java.lang.Object,java.lang.String,java.lang.String:1,2";
  private static final String STATIC_INPUT_VALIDATOR_VALIDATE_RETURNING_INT =
      "INPUT_VALIDATOR:XSS:foo.bar.securitycontrol.SecurityControlStaticTestSuite:"
      + "validateReturningInt";
  private static final String STATIC_INPUT_VALIDATOR_VALIDATE_OBJECT =
      "INPUT_VALIDATOR:XSS:foo.bar.securitycontrol.SecurityControlStaticTestSuite:validateObject";
  private static final String STATIC_INPUT_VALIDATOR_VALIDATE_LONG =
      "INPUT_VALIDATOR:XSS:foo.bar.securitycontrol.SecurityControlStaticTestSuite:validateLong";
  private static final String STATIC_INPUT_VALIDATOR_VALIDATE_SELECTED_LONG =
      "INPUT_VALIDATOR:XSS:foo.bar.securitycontrol.SecurityControlStaticTestSuite:"
      + "validateSelectedLong:0";
  // not static methods
  private static final String SANITIZER =
      "SANITIZER:XSS:foo.bar.securitycontrol.SecurityControlTestSuite:sanitize";
  private static final String SANITIZE_VALIDATE_OBJECT =
      "SANITIZER:XSS:foo.bar.securitycontrol.SecurityControlTestSuite:sanitizeObject";
  private static final String SANITIZE_INPUTS =
      "SANITIZER:XSS:foo.bar.securitycontrol.SecurityControlTestSuite:sanitizeInputs";
  private static final String SANITIZE_MANY_INPUTS =
      "SANITIZER:XSS:foo.bar.securitycontrol.SecurityControlTestSuite:sanitizeManyInputs";
  private static final String SANITIZE_INT =
      "SANITIZER:XSS:foo.bar.securitycontrol.SecurityControlTestSuite:sanitizeInt";
  private static final String SANITIZE_LONG =
      "SANITIZER:XSS:foo.bar.securitycontrol.SecurityControlTestSuite:sanitizeLong";
  private static final String INPUT_VALIDATOR_VALIDATE_ALL =
      "INPUT_VALIDATOR:XSS:foo.bar.securitycontrol.SecurityControlTestSuite:validateAll";
  private static final String INPUT_VALIDATOR_VALIDATE_OVERLOADED =
      "INPUT_VALIDATOR:XSS:foo.bar.securitycontrol.SecurityControlTestSuite:validate:"
      + "java.lang.Object,java.lang.String,java.lang.String:1,2";
  private static final String INPUT_VALIDATOR_VALIDATE_RETURNING_INT =
      "INPUT_VALIDATOR:XSS:foo.bar.securitycontrol.SecurityControlTestSuite:validateReturningInt";
  private static final String INPUT_VALIDATOR_VALIDATE_OBJECT =
      "INPUT_VALIDATOR:XSS:foo.bar.securitycontrol.SecurityControlTestSuite:validateObject";
  private static final String INPUT_VALIDATOR_VALIDATE_LONG =
      "INPUT_VALIDATOR:XSS:foo.bar.securitycontrol.SecurityControlTestSuite:validateLong";
  private static final String INPUT_VALIDATOR_VALIDATE_SELECTED_LONG =
      "INPUT_VALIDATOR:XSS:foo.bar.securitycontrol.SecurityControlTestSuite:validateSelectedLong:0";
  private static final int MARKS = XSS_MARK | CUSTOM_SECURITY_CONTROL_MARK;
  private IastMetricCollector mockCollector;

  @BeforeAll
  static void setupSpec() {
    String staticConfig = String.join(
        ";",
        STATIC_SANITIZER,
        STATIC_SANITIZE_VALIDATE_OBJECT,
        STATIC_SANITIZE_INPUTS,
        STATIC_SANITIZE_MANY_INPUTS,
        STATIC_SANITIZE_INT,
        STATIC_SANITIZE_LONG,
        STATIC_INPUT_VALIDATOR_VALIDATE_ALL,
        STATIC_INPUT_VALIDATOR_VALIDATE_OVERLOADED,
        STATIC_INPUT_VALIDATOR_VALIDATE_RETURNING_INT,
        STATIC_INPUT_VALIDATOR_VALIDATE_OBJECT,
        STATIC_INPUT_VALIDATOR_VALIDATE_LONG,
        STATIC_INPUT_VALIDATOR_VALIDATE_SELECTED_LONG
    );
    String config = String.join(
        ";",
        SANITIZER,
        SANITIZE_VALIDATE_OBJECT,
        SANITIZE_INPUTS,
        SANITIZE_MANY_INPUTS,
        SANITIZE_INT,
        SANITIZE_LONG,
        INPUT_VALIDATOR_VALIDATE_ALL,
        INPUT_VALIDATOR_VALIDATE_OVERLOADED,
        INPUT_VALIDATOR_VALIDATE_RETURNING_INT,
        INPUT_VALIDATOR_VALIDATE_OBJECT,
        INPUT_VALIDATOR_VALIDATE_LONG,
        INPUT_VALIDATOR_VALIDATE_SELECTED_LONG
    );
    String fullConfig = staticConfig + ";" + config;
    Instrumentation instrumentation = ByteBuddyAgent.install();
    Map<String, List<SecurityControl>> securityControls =
        SecurityControlFormatter.format(fullConfig);
    assertNotNull(securityControls);
    instrumentation.addTransformer(new IastSecurityControlTransformer(securityControls), true);
  }

  @BeforeEach
  void setup() {
    mockCollector = mock(IastMetricCollector.class);
    ctx.setCollector(mockCollector);
  }

  @ParameterizedTest(name = "test sanitize {0}")
  @MethodSource("testSanitizeArguments")
  void testSanitize(String description, Invocation invocation, List<Object> sanitized) {
    assertMarkedOnBothSuites(invocation, sanitized);
  }

  static Stream<Arguments> testSanitizeArguments() {
    Object object = new Object();
    return Stream.of(
        arguments(
            "sanitize",
            invocation(() -> SecurityControlStaticTestSuite.sanitize("test"), () -> new SecurityControlTestSuite()
              .sanitize("test")),
            singletonList("Sanitized")
        ),
        arguments(
            "sanitizeObject",
            invocation(() -> SecurityControlStaticTestSuite.sanitizeObject("test"), () -> new SecurityControlTestSuite()
              .sanitizeObject("test")),
            singletonList("Sanitized")
        ),
        arguments(
            "sanitizeInputs",
            invocation(() -> SecurityControlStaticTestSuite.sanitizeInputs("test1", object, 27), () -> new SecurityControlTestSuite()
              .sanitizeInputs("test1", object, 27)),
            singletonList("Sanitized")
        ),
        arguments(
            "sanitizeManyInputs",
            invocation(() -> SecurityControlStaticTestSuite.sanitizeManyInputs(
                "test",
                "test2",
                "test3",
                "test4",
                "test5",
                "test6",
                "test7",
                "test8",
                "test9",
                "test10"
            ), () -> new SecurityControlTestSuite()
              .sanitizeManyInputs(
                  "test",
                  "test2",
                  "test3",
                  "test4",
                  "test5",
                  "test6",
                  "test7",
                  "test8",
                  "test9",
                  "test10"
              )),
            singletonList("Sanitized")
        ),
        arguments(
            "sanitizeInt",
            invocation(() -> SecurityControlStaticTestSuite.sanitizeInt(1), () -> new SecurityControlTestSuite()
              .sanitizeInt(1)),
            emptyList()
        ),
        arguments(
            "sanitizeLong",
            invocation(() -> SecurityControlStaticTestSuite.sanitizeLong(1L), () -> new SecurityControlTestSuite()
              .sanitizeLong(1L)),
            emptyList()
        )
    );
  }

  @ParameterizedTest(name = "test validate {0}")
  @MethodSource("testValidateArguments")
  void testValidate(String description, Invocation invocation, List<Object> validated) {
    assertMarkedOnBothSuites(invocation, validated);
  }

  static Stream<Arguments> testValidateArguments() {
    Object object = new Object();
    return Stream.of(
        arguments(
            "validateAll(String)",
            invocation(() -> SecurityControlStaticTestSuite.validateAll("test"), () -> new SecurityControlTestSuite()
              .validateAll("test")),
            singletonList("test")
        ),
        arguments(
            "validateAll(String, String)",
            invocation(() -> SecurityControlStaticTestSuite.validateAll("test1", "test2"), () -> new SecurityControlTestSuite()
              .validateAll("test1", "test2")),
            asList("test1", "test2")
        ),
        arguments(
            "validateAll(long, String)",
            invocation(() -> SecurityControlStaticTestSuite.validateAll(1L, "test2"), () -> new SecurityControlTestSuite()
              .validateAll(1L, "test2")),
            singletonList("test2")
        ),
        arguments(
            "validateAll(10 strings)",
            invocation(() -> SecurityControlStaticTestSuite.validateAll(
                "test",
                "test2",
                "test3",
                "test4",
                "test5",
                "test6",
                "test7",
                "test8",
                "test9",
                "test10"
            ), () -> new SecurityControlTestSuite()
              .validateAll(
                  "test",
                  "test2",
                  "test3",
                  "test4",
                  "test5",
                  "test6",
                  "test7",
                  "test8",
                  "test9",
                  "test10"
              )),
            asList(
                "test",
                "test2",
                "test3",
                "test4",
                "test5",
                "test6",
                "test7",
                "test8",
                "test9",
                "test10"
            )
        ),
        arguments(
            "validate(String) not configured",
            invocation(() -> SecurityControlStaticTestSuite.validate("test"), () -> new SecurityControlTestSuite()
              .validate("test")),
            emptyList()
        ),
        arguments(
            "validate(Object, String, String)",
            invocation(() -> SecurityControlStaticTestSuite.validate(object, "test1", "test2"), () -> new SecurityControlTestSuite()
              .validate(object, "test1", "test2")),
            asList("test1", "test2")
        ),
        arguments(
            "validateReturningInt",
            invocation(() -> SecurityControlStaticTestSuite.validateReturningInt("test"), () -> new SecurityControlTestSuite()
              .validateReturningInt("test")),
            singletonList("test")
        ),
        arguments(
            "validateObject",
            invocation(() -> SecurityControlStaticTestSuite.validateObject(object), () -> new SecurityControlTestSuite()
              .validateObject(object)),
            singletonList(object)
        ),
        arguments(
            "validateLong(long, String)",
            invocation(() -> SecurityControlStaticTestSuite.validateLong(1L, "test2"), () -> new SecurityControlTestSuite()
              .validateLong(1L, "test2")),
            singletonList("test2")
        ),
        arguments(
            "validateLong(String, long)",
            invocation(() -> SecurityControlStaticTestSuite.validateLong("test2", 2L), () -> new SecurityControlTestSuite()
              .validateLong("test2", 2L)),
            singletonList("test2")
        ),
        arguments(
            "validateLong(long, String, long)",
            invocation(() -> SecurityControlStaticTestSuite.validateLong(1L, "test2", 2L), () -> new SecurityControlTestSuite()
              .validateLong(1L, "test2", 2L)),
            singletonList("test2")
        ),
        arguments(
            "validateSelectedLong(long)",
            invocation(() -> SecurityControlStaticTestSuite.validateSelectedLong(1L), () -> new SecurityControlTestSuite()
              .validateSelectedLong(1L)),
            emptyList()
        ),
        arguments(
            "validateSelectedLong(long, long)",
            invocation(() -> SecurityControlStaticTestSuite.validateSelectedLong(1L, 2L), () -> new SecurityControlTestSuite()
              .validateSelectedLong(1L, 2L)),
            emptyList()
        )
    );
  }

  @TableTest({
      "scenario                                 | value      | mark                      "
      + "                         | expected",
      "null value                               |            | NOT_MARKED                "
      + "                         | 0       ",
      "not tainted                              | /var       | NOT_MARKED                "
      + "                         | 0       ",
      "tainted, not marked                      | /==>var<== | NOT_MARKED                "
      + "                         | 0       ",
      "tainted, XSS mark                        | /==>var<== | XSS_MARK                  "
      + "                         | 0       ",
      "tainted, SQL injection mark              | /==>var<== | SQL_INJECTION_MARK        "
      + "                         | 0       ",
      "tainted, SQL injection and security mark | /==>var<== | [SQL_INJECTION_MARK, "
      + "CUSTOM_SECURITY_CONTROL_MARK] | 0       ",
      "tainted, XSS and security control mark   | /==>var<== | [XSS_MARK, CUSTOM_"
      + "SECURITY_CONTROL_MARK]           | 1       "
  })
  void testMetrics(String value, @ConvertWith(MarksConverter.class) int mark, int expected) {
    // setup:
    XssModuleImpl iastModule = new XssModuleImpl(dependencies);
    String param = mapTainted(value, mark);
    // when:
    iastModule.onXss(param);
    // then:
    verify(mockCollector, times(expected))
      .addMetric(SUPPRESSED_VULNERABILITIES, VulnerabilityTypes.XSS, 1);
  }

  /**
   * Calls the method on the static and on the instance suite, checking each time that exactly the
   * given values are marked as secured and nothing else happens.
   */
  private void assertMarkedOnBothSuites(Invocation invocation, List<Object> marked) {
    PropagationModule propagationModule = mock(PropagationModule.class);
    InstrumentationBridge.registerIastModule(propagationModule);
    // when:
    invocation.onStaticSuite.run();
    // then:
    assertMarked(propagationModule, marked);
    // when:
    clearInvocations(propagationModule, mockCollector);
    invocation.onSuiteInstance.run();
    // then:
    assertMarked(propagationModule, marked);
  }

  private void assertMarked(PropagationModule propagationModule, List<Object> marked) {
    for (Object value : marked) {
      verify(propagationModule).markIfTainted(value, MARKS);
    }
    verifyNoMoreInteractions(propagationModule, mockCollector);
  }

  private String mapTainted(String value, int mark) {
    String result = addFromTaintFormat(ctx.getTaintedObjects(), value, mark);
    objectHolder.add(result);
    return result;
  }

  private static Invocation invocation(Runnable onStaticSuite, Runnable onSuiteInstance) {
    return new Invocation(onStaticSuite, onSuiteInstance);
  }

  /**
   * The same security control method called on the static and on a new instance test suite.
   *
   * <p>Only {@link Runnable}s are used: a lambda taking a suite parameter would make JUnit load the
   * suite class when reflecting on the test class, before the transformer is installed.
   */
  static final class Invocation {
    final Runnable onStaticSuite;
    final Runnable onSuiteInstance;

    Invocation(Runnable onStaticSuite, Runnable onSuiteInstance) {
      this.onStaticSuite = onStaticSuite;
      this.onSuiteInstance = onSuiteInstance;
    }
  }
}
