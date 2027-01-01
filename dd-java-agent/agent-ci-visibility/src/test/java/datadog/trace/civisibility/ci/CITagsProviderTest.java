package datadog.trace.civisibility.ci;

import static datadog.trace.api.git.UserSuppliedGitInfoBuilder.DD_GIT_COMMIT_SHA;
import static datadog.trace.api.git.UserSuppliedGitInfoBuilder.DD_GIT_REPOSITORY_URL;
import static datadog.trace.bootstrap.instrumentation.api.Tags.GIT_BRANCH;
import static datadog.trace.bootstrap.instrumentation.api.Tags.GIT_COMMIT_AUTHOR_DATE;
import static datadog.trace.bootstrap.instrumentation.api.Tags.GIT_COMMIT_AUTHOR_EMAIL;
import static datadog.trace.bootstrap.instrumentation.api.Tags.GIT_COMMIT_AUTHOR_NAME;
import static datadog.trace.bootstrap.instrumentation.api.Tags.GIT_COMMIT_COMMITTER_DATE;
import static datadog.trace.bootstrap.instrumentation.api.Tags.GIT_COMMIT_COMMITTER_EMAIL;
import static datadog.trace.bootstrap.instrumentation.api.Tags.GIT_COMMIT_COMMITTER_NAME;
import static datadog.trace.bootstrap.instrumentation.api.Tags.GIT_COMMIT_MESSAGE;
import static datadog.trace.bootstrap.instrumentation.api.Tags.GIT_COMMIT_SHA;
import static datadog.trace.bootstrap.instrumentation.api.Tags.GIT_REPOSITORY_URL;
import static datadog.trace.civisibility.CiVisibilityRepoServicesTestFixture.buildPullRequestInfo;
import static datadog.trace.util.ConfigStrings.propertyNameToEnvironmentVariableName;
import static java.util.Collections.emptyList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import datadog.trace.api.Config;
import datadog.trace.api.git.GitInfoProvider;
import datadog.trace.api.git.UserSuppliedGitInfoBuilder;
import datadog.trace.civisibility.ci.CISpecExtractor.CISpec;
import datadog.trace.civisibility.ci.env.CiEnvironmentImpl;
import datadog.trace.civisibility.git.CILocalGitInfoBuilder;
import datadog.trace.civisibility.git.CIProviderGitInfoBuilder;
import datadog.trace.civisibility.git.tree.GitClient;
import datadog.trace.civisibility.git.tree.NoOpGitClient;
import datadog.trace.test.util.ControllableEnvironmentVariables;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

// PER_CLASS so the method source can use the provider name supplied by each subclass
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class CITagsProviderTest {
  static final String CI_WORKSPACE_PATH_FOR_TESTS = "ci/ci_workspace_for_tests";
  static final String GIT_FOLDER_FOR_TESTS = "git_folder_for_tests";
  /**
   * Remote commit SHA that does not match the local fixture commit.
   */
  static final String REMOTE_COMMIT_SHA = "0000000000000000000000000000000000000000";
  private static final String LOCAL_REPOSITORY_URL = "https://some-host/some-user/some-repo.git";
  protected String localFSGitWorkspace;
  protected ControllableEnvironmentVariables env;
  private String originalUserHome;

  @BeforeAll
  void resolveWorkspace() throws URISyntaxException {
    localFSGitWorkspace = resolvePath(CI_WORKSPACE_PATH_FOR_TESTS).toFile().getAbsolutePath();
  }

  @BeforeEach
  void setupEnvironment() {
    env = ControllableEnvironmentVariables.setup();
    originalUserHome = System.getProperty("user.home");
  }

  @AfterEach
  void cleanup() {
    env.clear();
    System.setProperty("user.home", originalUserHome);
  }

  List<CISpec> ciSpecs() throws IOException {
    return CISpecExtractor.extract(getProviderName());
  }

  @ParameterizedTest(name = "test ci provider info is set properly: {0}")
  @MethodSource("ciSpecs")
  void testCiProviderInfoIsSetProperly(CISpec ciSpec) throws IOException {
    ciSpec.getEnv().forEach((name, value) -> {
      env.set(name, value);
      if ("HOME".equals(name)) {
        System.setProperty("user.home", value);
      }
    });

    Properties properties = new Properties();
    properties.setProperty("dd.civisibility.enabled", "true");
    Config config = Config.get(properties);
    CiEnvironmentImpl environment = new CiEnvironmentImpl(env.getAll());
    CIProviderInfoFactory ciProviderInfoFactory =
        new CIProviderInfoFactory(config, GIT_FOLDER_FOR_TESTS, environment);
    CIProviderInfo ciProviderInfo =
        ciProviderInfoFactory.createCIProviderInfo(getCiSpecWorkspacePath());
    CIInfo ciInfo = ciProviderInfo.buildCIInfo();
    PullRequestInfo prInfo =
        buildPullRequestInfo(config, environment, ciProviderInfo, NoOpGitClient.INSTANCE, true);
    Map<String, String> tags = ciTagsProvider().getCiTags(ciInfo, prInfo);
    String mergeSha = ciProviderInfo.getMergeCommitSha();
    if (mergeSha != null) {
      tags.put("ci.git.merge_commit_sha", mergeSha);
    }

    if (!UnknownCIInfo.UNKNOWN_PROVIDER_NAME.equals(ciSpec.getProviderName())) {
      Collection<String> tagMismatches = ciSpec.getTagMismatches(tags);
      assertEquals(emptyList(), tagMismatches);
    }
  }

  @Test
  void testUserSuppliedCommitHashTakesPrecedenceOverAutoDetectedGitInfo() {
    buildRemoteGitInfoEmpty().forEach(env::set);
    env.set(
        propertyNameToEnvironmentVariableName(DD_GIT_COMMIT_SHA),
        "1234567890123456789012345678901234567890"
    );

    Map<String, String> tags = buildCiTagsWithoutPullRequest();

    assertEquals("1234567890123456789012345678901234567890", tags.get(GIT_COMMIT_SHA));
  }

  @Test
  void testUserSuppliedRepoUrlTakesPrecedenceOverAutoDetectedGitInfo() {
    buildRemoteGitInfoEmpty().forEach(env::set);
    env.set(propertyNameToEnvironmentVariableName(DD_GIT_REPOSITORY_URL), "local supplied repo url");

    Map<String, String> tags = buildCiTagsWithoutPullRequest();

    assertEquals("local supplied repo url", tags.get(GIT_REPOSITORY_URL));
  }

  @Test
  void testSetLocalGitInfoIfRemoteGitInfoIsNotPresent() {
    assumeTrue(isWorkspaceAwareCi());
    buildRemoteGitInfoEmpty().forEach(env::set);

    Map<String, String> tags = buildCiTagsWithoutPullRequest();

    assertEquals(LOCAL_REPOSITORY_URL, tags.get(GIT_REPOSITORY_URL));
    assertEquals("master", tags.get(GIT_BRANCH));
    assertEquals("0797c248e019314fc1d91a483e859b32f4509953", tags.get(GIT_COMMIT_SHA));
    assertEquals("John Doe", tags.get(GIT_COMMIT_AUTHOR_NAME));
    assertEquals("john@doe.com", tags.get(GIT_COMMIT_AUTHOR_EMAIL));
    assertEquals("2021-02-12T13:47:48.000Z", tags.get(GIT_COMMIT_AUTHOR_DATE));
    assertEquals("Jane Doe", tags.get(GIT_COMMIT_COMMITTER_NAME));
    assertEquals("jane@doe.com", tags.get(GIT_COMMIT_COMMITTER_EMAIL));
    assertEquals("2021-02-12T13:48:44.000Z", tags.get(GIT_COMMIT_COMMITTER_DATE));
    assertEquals("This is a commit message\n", tags.get(GIT_COMMIT_MESSAGE));
  }

  @Test
  void testAvoidSettingLocalGitInfoIfRemoteCommitDoesNotMatch()
      throws IOException,
      TimeoutException,
      InterruptedException {
    assumeTrue(isCi() && isRemoteCommitSupported());
    buildRemoteGitInfoMismatchLocalGit().forEach(env::set);
    // point the git client at the fixture, so that providers without a workspace read it too
    String localGitFolder = Paths.get(localFSGitWorkspace, GIT_FOLDER_FOR_TESTS).toString();
    CIInfo ciInfo = createCiProviderInfo().buildCIInfo();
    Map<String, String> tags =
        ciTagsProvider(stubGitClientFactory(localGitFolder))
      .getCiTags(ciInfo, PullRequestInfo.EMPTY);
    // repository URL and branch come from the local fixture, the commit SHA from the provider
    assertEquals(LOCAL_REPOSITORY_URL, tags.get(GIT_REPOSITORY_URL));
    assertEquals("master", tags.get(GIT_BRANCH));
    assertEquals(REMOTE_COMMIT_SHA, tags.get(GIT_COMMIT_SHA));
    assertNull(tags.get(GIT_COMMIT_AUTHOR_NAME));
    assertNull(tags.get(GIT_COMMIT_AUTHOR_EMAIL));
    assertNull(tags.get(GIT_COMMIT_AUTHOR_DATE));
    assertNull(tags.get(GIT_COMMIT_COMMITTER_NAME));
    assertNull(tags.get(GIT_COMMIT_COMMITTER_EMAIL));
    assertNull(tags.get(GIT_COMMIT_COMMITTER_DATE));
    assertNull(tags.get(GIT_COMMIT_MESSAGE));
  }

  abstract String getProviderName();

  Map<String, String> buildRemoteGitInfoEmpty() {
    return new HashMap<>();
  }

  Map<String, String> buildRemoteGitInfoMismatchLocalGit() {
    return new HashMap<>();
  }

  CITagsProvider ciTagsProvider() {
    return ciTagsProvider(stubGitClientFactory());
  }

  private CITagsProvider ciTagsProvider(GitClient.Factory gitClientFactory) {
    GitInfoProvider gitInfoProvider = new GitInfoProvider();
    gitInfoProvider.registerGitInfoBuilder(new UserSuppliedGitInfoBuilder());
    gitInfoProvider.registerGitInfoBuilder(
        new CIProviderGitInfoBuilder(Config.get(), new CiEnvironmentImpl(env.getAll()))
    );
    gitInfoProvider.registerGitInfoBuilder(
        new CILocalGitInfoBuilder(gitClientFactory, GIT_FOLDER_FOR_TESTS)
    );
    return new CITagsProvider(gitInfoProvider);
  }

  static GitClient.Factory stubGitClientFactory() {
    GitClient.Factory gitClientFactory = mock(GitClient.Factory.class);
    when(gitClientFactory.create(any())).thenReturn(mock(GitClient.class));
    return gitClientFactory;
  }

  private static GitClient.Factory stubGitClientFactory(String gitFolder)
      throws IOException,
      TimeoutException,
      InterruptedException {
    GitClient gitClient = mock(GitClient.class);
    when(gitClient.getGitFolder()).thenReturn(gitFolder);
    GitClient.Factory gitClientFactory = mock(GitClient.Factory.class);
    when(gitClientFactory.create(any())).thenReturn(gitClient);
    return gitClientFactory;
  }

  private CIProviderInfo createCiProviderInfo() {
    CIProviderInfoFactory ciProviderInfoFactory = new CIProviderInfoFactory(
        Config.get(),
        GIT_FOLDER_FOR_TESTS,
        new CiEnvironmentImpl(env.getAll())
    );
    return ciProviderInfoFactory.createCIProviderInfo(getWorkspacePath());
  }

  private Map<String, String> buildCiTagsWithoutPullRequest() {
    CIInfo ciInfo = createCiProviderInfo().buildCIInfo();
    return ciTagsProvider().getCiTags(ciInfo, PullRequestInfo.EMPTY);
  }

  static Path resolvePath(String workspace) throws URISyntaxException {
    return Paths.get(CITagsProviderTest.class.getClassLoader().getResource(workspace).toURI());
  }

  /**
   * Workspace used to build the provider info of the CI spec test.
   */
  Path getCiSpecWorkspacePath() {
    return getWorkspacePath();
  }

  Path getWorkspacePath() {
    return Paths.get(localFSGitWorkspace);
  }

  boolean isCi() {
    return true;
  }

  boolean isWorkspaceAwareCi() {
    return getWorkspacePath() != null;
  }

  /**
   * Whether {@link #buildRemoteGitInfoMismatchLocalGit()} supplies a remote commit SHA.
   */
  boolean isRemoteCommitSupported() {
    return true;
  }
}
