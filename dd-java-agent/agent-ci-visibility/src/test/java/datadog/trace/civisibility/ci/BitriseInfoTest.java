package datadog.trace.civisibility.ci;

import static datadog.trace.civisibility.ci.BitriseInfo.BITRISE;
import static datadog.trace.civisibility.ci.BitriseInfo.BITRISE_WORKSPACE_PATH;

import java.util.HashMap;
import java.util.Map;

class BitriseInfoTest extends CITagsProviderTest {

  @Override
  String getProviderName() {
    return BitriseInfo.BITRISE_PROVIDER_NAME;
  }

  @Override
  Map<String, String> buildRemoteGitInfoEmpty() {
    Map<String, String> map = new HashMap<>();
    map.put(BITRISE, "true");
    map.put(BITRISE_WORKSPACE_PATH, localFSGitWorkspace);
    return map;
  }

  @Override
  Map<String, String> buildRemoteGitInfoMismatchLocalGit() {
    Map<String, String> map = new HashMap<>();
    map.put(BITRISE, "true");
    map.put(BITRISE_WORKSPACE_PATH, localFSGitWorkspace);
    map.put(BitriseInfo.BITRISE_GIT_COMMIT, "0000000000000000000000000000000000000000");
    return map;
  }
}
