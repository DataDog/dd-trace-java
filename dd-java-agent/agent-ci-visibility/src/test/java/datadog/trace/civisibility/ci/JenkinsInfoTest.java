package datadog.trace.civisibility.ci;

import static datadog.trace.civisibility.ci.JenkinsInfo.JENKINS;
import static datadog.trace.civisibility.ci.JenkinsInfo.JENKINS_WORKSPACE_PATH;

import java.util.HashMap;
import java.util.Map;

class JenkinsInfoTest extends CITagsProviderTest {

  @Override
  String getProviderName() {
    return JenkinsInfo.JENKINS_PROVIDER_NAME;
  }

  @Override
  Map<String, String> buildRemoteGitInfoEmpty() {
    Map<String, String> map = new HashMap<>();
    map.put(JENKINS, "true");
    map.put(JENKINS_WORKSPACE_PATH, localFSGitWorkspace);
    return map;
  }

  @Override
  Map<String, String> buildRemoteGitInfoMismatchLocalGit() {
    Map<String, String> map = buildRemoteGitInfoEmpty();
    map.put(JenkinsInfo.JENKINS_GIT_COMMIT, REMOTE_COMMIT_SHA);
    return map;
  }
}
