package datadog.trace.civisibility.git;

import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.api.Config;
import datadog.trace.api.git.GitInfo;
import datadog.trace.civisibility.ci.env.CiEnvironmentImpl;
import datadog.trace.test.util.ControllableEnvironmentVariables;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class CIProviderGitInfoBuilderTest {

  private ControllableEnvironmentVariables env;

  @BeforeEach
  void setup() {
    env = ControllableEnvironmentVariables.setup();
  }

  @AfterEach
  void cleanup() {
    env.clear();
  }

  @Test
  void testBuildsEmptyGitInfoInAnUnknownRepository() {
    // setup
    CIProviderGitInfoBuilder builder =
        new CIProviderGitInfoBuilder(Config.get(), new CiEnvironmentImpl(env.getAll()));

    // when
    GitInfo gitInfo = builder.build(null);

    // then
    assertTrue(gitInfo.isEmpty());
  }
}
