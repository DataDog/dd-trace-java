package datadog.trace.civisibility.ci;

import static datadog.trace.civisibility.ci.DroneInfo.DRONE;
import static datadog.trace.civisibility.ci.DroneInfo.DRONE_WORKSPACE;

import java.util.HashMap;
import java.util.Map;

class DroneInfoTest extends CITagsProviderTest {

  @Override
  String getProviderName() {
    return DroneInfo.DRONE_PROVIDER_NAME;
  }

  @Override
  Map<String, String> buildRemoteGitInfoEmpty() {
    Map<String, String> map = new HashMap<>();
    map.put(DRONE, "true");
    map.put(DRONE_WORKSPACE, localFSGitWorkspace);
    return map;
  }

  @Override
  Map<String, String> buildRemoteGitInfoMismatchLocalGit() {
    Map<String, String> map = new HashMap<>();
    map.put(DRONE, "true");
    map.put(DRONE_WORKSPACE, localFSGitWorkspace);
    map.put(DroneInfo.DRONE_COMMIT_SHA, "0000000000000000000000000000000000000000");
    return map;
  }
}
