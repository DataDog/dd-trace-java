package datadog.trace.civisibility.ci;

import static datadog.trace.civisibility.ci.CircleCIInfo.CIRCLECI;
import static datadog.trace.civisibility.ci.CircleCIInfo.CIRCLECI_WORKSPACE_PATH;

import java.util.HashMap;
import java.util.Map;

class CircleCIInfoTest extends CITagsProviderTest {

  @Override
  String getProviderName() {
    return CircleCIInfo.CIRCLECI_PROVIDER_NAME;
  }

  @Override
  Map<String, String> buildRemoteGitInfoEmpty() {
    Map<String, String> map = new HashMap<>();
    map.put(CIRCLECI, "true");
    map.put(CIRCLECI_WORKSPACE_PATH, localFSGitWorkspace);
    return map;
  }

  @Override
  Map<String, String> buildRemoteGitInfoMismatchLocalGit() {
    Map<String, String> map = new HashMap<>();
    map.put(CIRCLECI, "true");
    map.put(CIRCLECI_WORKSPACE_PATH, localFSGitWorkspace);
    map.put(CircleCIInfo.CIRCLECI_GIT_COMMIT, "0000000000000000000000000000000000000000");
    return map;
  }
}
