package datadog.config.test;

import static org.junit.platform.commons.support.AnnotationSupport.findRepeatableAnnotations;

import datadog.config.Config;
import java.lang.reflect.AnnotatedElement;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.ParameterContext;
import org.junit.jupiter.api.extension.ParameterResolver;

/**
 * Resolves test parameters of type {@link Config}, built by {@link TestConfigs} from the {@link
 * SetConfig} values of the test class and method.
 *
 * <pre>
 * &#64;ExtendWith(ConfigExtension.class)
 * &#64;SetConfig(name = "DD_SITE", value = "datad0g.com")
 * class ExampleTest {
 *   &#64;Test
 *   &#64;SetConfig(name = "DD_EXAMPLE_TIMEOUT", value = "10")
 *   void truncatesLongContent(Config config) {
 *     // ...
 *   }
 * }
 * </pre>
 */
public final class ConfigExtension implements ParameterResolver {
  @Override
  public boolean supportsParameter(ParameterContext parameter, ExtensionContext context) {
    return parameter.getParameter().getType() == Config.class;
  }

  @Override
  public Config resolveParameter(ParameterContext parameter, ExtensionContext context) {
    TestConfigs.Builder builder = TestConfigs.builder();
    set(builder, context.getRequiredTestClass());
    context.getTestMethod().ifPresent(method -> set(builder, method));
    return builder.build();
  }

  private static void set(TestConfigs.Builder builder, AnnotatedElement element) {
    for (SetConfig value : findRepeatableAnnotations(element, SetConfig.class)) {
      builder.set(value.name(), value.value());
    }
  }
}
