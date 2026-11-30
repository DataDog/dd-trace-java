package datadog.trace.civisibility.ci;

import static datadog.trace.civisibility.ci.TravisInfo.TRAVIS;
import static datadog.trace.civisibility.ci.TravisInfo.TRAVIS_WORKSPACE_PATH;

import java.util.HashMap;
import java.util.Map;

class TravisInfoTest extends CITagsProviderTest {

  @Override
  String getProviderName() {
    return TravisInfo.TRAVIS_PROVIDER_NAME;
  }

  @Override
  Map<String, String> buildRemoteGitInfoEmpty() {
    Map<String, String> map = new HashMap<>();
    map.put(TRAVIS, "true");
    map.put(TRAVIS_WORKSPACE_PATH, localFSGitWorkspace);
    return map;
  }

  @Override
  Map<String, String> buildRemoteGitInfoMismatchLocalGit() {
    Map<String, String> map = new HashMap<>();
    map.put(TRAVIS, "true");
    map.put(TRAVIS_WORKSPACE_PATH, localFSGitWorkspace);
    map.put(TravisInfo.TRAVIS_GIT_COMMIT, "0000000000000000000000000000000000000000");
    return map;
  }
}
