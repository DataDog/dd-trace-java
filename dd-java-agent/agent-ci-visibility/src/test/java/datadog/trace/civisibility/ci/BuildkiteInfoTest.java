package datadog.trace.civisibility.ci;

import static datadog.trace.civisibility.ci.BuildkiteInfo.BUILDKITE;
import static datadog.trace.civisibility.ci.BuildkiteInfo.BUILDKITE_WORKSPACE_PATH;

import java.util.HashMap;
import java.util.Map;

class BuildkiteInfoTest extends CITagsProviderTest {

  @Override
  String getProviderName() {
    return BuildkiteInfo.BUILDKITE_PROVIDER_NAME;
  }

  @Override
  Map<String, String> buildRemoteGitInfoEmpty() {
    Map<String, String> map = new HashMap<>();
    map.put(BUILDKITE, "true");
    map.put(BUILDKITE_WORKSPACE_PATH, localFSGitWorkspace);
    return map;
  }

  @Override
  Map<String, String> buildRemoteGitInfoMismatchLocalGit() {
    Map<String, String> map = new HashMap<>();
    map.put(BUILDKITE, "true");
    map.put(BUILDKITE_WORKSPACE_PATH, localFSGitWorkspace);
    map.put(BuildkiteInfo.BUILDKITE_GIT_COMMIT, "0000000000000000000000000000000000000000");
    return map;
  }
}
