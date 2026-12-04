package datadog.trace.civisibility.ci;

import static org.junit.jupiter.api.Assertions.assertEquals;

import datadog.trace.api.Config;
import datadog.trace.civisibility.ci.env.CiEnvironmentImpl;
import datadog.trace.test.util.ControllableEnvironmentVariables;
import java.nio.file.Paths;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.tabletest.junit.TableTest;

class CIProviderInfoFactoryTest {

  private ControllableEnvironmentVariables env;

  @BeforeEach
  void setup() {
    env = ControllableEnvironmentVariables.setup();
  }

  @AfterEach
  void cleanup() {
    env.clear();
  }

  @TableTest({
    "scenario        | ciKeySelector          | ciInfoClass                                     ",
    "Jenkins         | JENKINS_URL            | datadog.trace.civisibility.ci.JenkinsInfo       ",
    "GitLab          | GITLAB_CI              | datadog.trace.civisibility.ci.GitLabInfo        ",
    "Travis          | TRAVIS                 | datadog.trace.civisibility.ci.TravisInfo        ",
    "CircleCI        | CIRCLECI               | datadog.trace.civisibility.ci.CircleCIInfo      ",
    "AppVeyor        | APPVEYOR               | datadog.trace.civisibility.ci.AppVeyorInfo      ",
    "Azure Pipelines | TF_BUILD               | datadog.trace.civisibility.ci.AzurePipelinesInfo",
    "GitHub Actions  | GITHUB_ACTION          | datadog.trace.civisibility.ci.GithubActionsInfo ",
    "Bitbucket       | BITBUCKET_BUILD_NUMBER | datadog.trace.civisibility.ci.BitBucketInfo     ",
    "Buildkite       | BUILDKITE              | datadog.trace.civisibility.ci.BuildkiteInfo     ",
    "Bitrise         | BITRISE_BUILD_SLUG     | datadog.trace.civisibility.ci.BitriseInfo       ",
    "unknown         | none                   | datadog.trace.civisibility.ci.UnknownCIInfo     "
  })
  void testCorrectInfoIsSelected(String ciKeySelector, Class<?> ciInfoClass) {
    env.set(ciKeySelector, "true");

    CIProviderInfoFactory ciProviderInfoFactory =
        new CIProviderInfoFactory(Config.get(), new CiEnvironmentImpl(env.getAll()));
    CIProviderInfo ciProviderInfo =
        ciProviderInfoFactory.createCIProviderInfo(Paths.get("").toAbsolutePath());

    assertEquals(ciInfoClass, ciProviderInfo.getClass());
  }
}
