package datadog.trace.civisibility.ci;

import static datadog.trace.bootstrap.instrumentation.api.Tags.CI_WORKSPACE_PATH;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import datadog.trace.api.Config;
import datadog.trace.api.git.GitInfoProvider;
import datadog.trace.api.git.UserSuppliedGitInfoBuilder;
import datadog.trace.bootstrap.instrumentation.api.Tags;
import datadog.trace.civisibility.ci.env.CiEnvironmentImpl;
import datadog.trace.civisibility.git.CILocalGitInfoBuilder;
import datadog.trace.civisibility.git.CIProviderGitInfoBuilder;
import java.net.URISyntaxException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class UnknownCIInfoTest extends CITagsProviderTest {
  private static final String TARGET_FOLDER_DOES_NOT_EXIST = "this-target-folder-does-not-exist";
  private Path workspaceForTests;

  @BeforeAll
  void resolveWorkspaceForTests() throws URISyntaxException {
    workspaceForTests = resolvePath(CI_WORKSPACE_PATH_FOR_TESTS);
  }

  @Override
  String getProviderName() {
    return UnknownCIInfo.UNKNOWN_PROVIDER_NAME;
  }

  @Test
  void testInfoIsSetProperlyFromLocalWorkspace() {
    Map<String, String> expectedTags = new HashMap<>();
    expectedTags.put(CI_WORKSPACE_PATH, workspaceForTests.toString());
    expectedTags.put(Tags.GIT_REPOSITORY_URL, "https://some-host/some-user/some-repo.git");
    expectedTags.put(Tags.GIT_BRANCH, "master");
    expectedTags.put(Tags.GIT_COMMIT_SHA, "0797c248e019314fc1d91a483e859b32f4509953");
    expectedTags.put(Tags.GIT_COMMIT_MESSAGE, "This is a commit message\n");
    expectedTags.put(Tags.GIT_COMMIT_AUTHOR_NAME, "John Doe");
    expectedTags.put(Tags.GIT_COMMIT_AUTHOR_EMAIL, "john@doe.com");
    expectedTags.put(Tags.GIT_COMMIT_AUTHOR_DATE, "2021-02-12T13:47:48.000Z");
    expectedTags.put(Tags.GIT_COMMIT_COMMITTER_NAME, "Jane Doe");
    expectedTags.put(Tags.GIT_COMMIT_COMMITTER_EMAIL, "jane@doe.com");
    expectedTags.put(Tags.GIT_COMMIT_COMMITTER_DATE, "2021-02-12T13:48:44.000Z");

    CIProviderInfoFactory ciProviderInfoFactory = new CIProviderInfoFactory(
        Config.get(),
        GIT_FOLDER_FOR_TESTS,
        new CiEnvironmentImpl(env.getAll())
    );
    CIProviderInfo ciProviderInfo = ciProviderInfoFactory.createCIProviderInfo(workspaceForTests);
    CIInfo ciInfo = ciProviderInfo.buildCIInfo();
    Map<String, String> ciTags = ciTagsProvider().getCiTags(ciInfo, PullRequestInfo.EMPTY);

    assertEquals(expectedTags, ciTags);
  }

  @Test
  void testWorkspaceIsNullIfTargetFolderDoesNotExist() {
    GitInfoProvider gitInfoProvider = new GitInfoProvider();
    gitInfoProvider.registerGitInfoBuilder(new UserSuppliedGitInfoBuilder());
    gitInfoProvider.registerGitInfoBuilder(
        new CIProviderGitInfoBuilder(Config.get(), new CiEnvironmentImpl(env.getAll()))
    );
    gitInfoProvider.registerGitInfoBuilder(
        new CILocalGitInfoBuilder(stubGitClientFactory(), TARGET_FOLDER_DOES_NOT_EXIST)
    );
    CIProviderInfoFactory ciProviderInfoFactory = new CIProviderInfoFactory(
        Config.get(),
        TARGET_FOLDER_DOES_NOT_EXIST,
        new CiEnvironmentImpl(env.getAll())
    );

    CIProviderInfo ciProviderInfo = ciProviderInfoFactory.createCIProviderInfo(workspaceForTests);
    CIInfo ciInfo = ciProviderInfo.buildCIInfo();
    CITagsProvider ciTagsProvider = new CITagsProvider(gitInfoProvider);
    Map<String, String> ciTags = ciTagsProvider.getCiTags(ciInfo, PullRequestInfo.EMPTY);

    assertNull(ciTags.get(CI_WORKSPACE_PATH));
  }

  @Override
  boolean isCi() {
    return false;
  }
}
