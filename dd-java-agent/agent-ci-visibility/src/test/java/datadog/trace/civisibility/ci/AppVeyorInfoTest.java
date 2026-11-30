package datadog.trace.civisibility.ci;

import static datadog.trace.civisibility.ci.AppVeyorInfo.APPVEYOR;
import static datadog.trace.civisibility.ci.AppVeyorInfo.APPVEYOR_WORKSPACE_PATH;

import java.util.HashMap;
import java.util.Map;

class AppVeyorInfoTest extends CITagsProviderTest {

  @Override
  String getProviderName() {
    return AppVeyorInfo.APPVEYOR_PROVIDER_NAME;
  }

  @Override
  Map<String, String> buildRemoteGitInfoEmpty() {
    Map<String, String> map = new HashMap<>();
    map.put(APPVEYOR, "true");
    map.put(APPVEYOR_WORKSPACE_PATH, localFSGitWorkspace);
    return map;
  }

  @Override
  Map<String, String> buildRemoteGitInfoMismatchLocalGit() {
    Map<String, String> map = new HashMap<>();
    map.put(APPVEYOR, "true");
    map.put(APPVEYOR_WORKSPACE_PATH, localFSGitWorkspace);
    map.put(AppVeyorInfo.APPVEYOR_REPO_PROVIDER, "github");
    map.put(AppVeyorInfo.APPVEYOR_REPO_COMMIT, "0000000000000000000000000000000000000000");
    return map;
  }
}
