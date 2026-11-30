package datadog.trace.civisibility.ci;

import static datadog.trace.civisibility.ci.GitLabInfo.GITLAB;
import static datadog.trace.civisibility.ci.GitLabInfo.GITLAB_WORKSPACE_PATH;

import java.util.HashMap;
import java.util.Map;

class GitLabInfoTest extends CITagsProviderTest {

  @Override
  String getProviderName() {
    return GitLabInfo.GITLAB_PROVIDER_NAME;
  }

  @Override
  Map<String, String> buildRemoteGitInfoEmpty() {
    Map<String, String> map = new HashMap<>();
    map.put(GITLAB, "true");
    map.put(GITLAB_WORKSPACE_PATH, localFSGitWorkspace);
    return map;
  }

  @Override
  Map<String, String> buildRemoteGitInfoMismatchLocalGit() {
    Map<String, String> map = new HashMap<>();
    map.put(GITLAB, "true");
    map.put(GITLAB_WORKSPACE_PATH, localFSGitWorkspace);
    map.put(GitLabInfo.GITLAB_GIT_COMMIT, "0000000000000000000000000000000000000000");
    return map;
  }
}
