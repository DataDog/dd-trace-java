package org.example;

import static org.junit.jupiter.api.Assertions.fail;

import java.util.stream.Stream;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.TestTemplateInvocationContext;
import org.junit.jupiter.api.extension.TestTemplateInvocationContextProvider;

public class TestFailedTemplateWithDisplayNameError {
  @org.junit.jupiter.api.TestTemplate
  @ExtendWith(InvocationContextProvider.class)
  void test_template() {
    fail("Template invocation failed");
  }

  static class InvocationContextProvider implements TestTemplateInvocationContextProvider {
    @Override
    public boolean supportsTestTemplate(ExtensionContext context) {
      return true;
    }

    @Override
    public Stream<TestTemplateInvocationContext> provideTestTemplateInvocationContexts(
        ExtensionContext context) {
      return Stream.of(
          new TestTemplateInvocationContext() {
            private int displayNameCalls;

            @Override
            public String getDisplayName(int invocationIndex) {
              // Allow the original descriptor and first retry descriptor to be constructed.
              if (++displayNameCalls > 2) {
                throw new IllegalStateException("Display name unavailable for the next retry");
              }
              return "failing invocation";
            }
          });
    }
  }
}
