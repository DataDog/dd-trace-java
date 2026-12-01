package datadog.trace.civisibility.ci;

import static datadog.trace.civisibility.ci.TeamcityInfo.TEAMCITY;

import java.util.HashMap;
import java.util.Map;

class TeamcityInfoTest extends CITagsProviderTest {

  @Override
  String getProviderName() {
    return TeamcityInfo.TEAMCITY_PROVIDER_NAME;
  }

  @Override
  Map<String, String> buildRemoteGitInfoEmpty() {
    Map<String, String> map = new HashMap<>();
    map.put(TEAMCITY, "true");
    return map;
  }

  @Override
  boolean isWorkspaceAwareCi() {
    return false;
  }

  @Override
  boolean isRemoteCommitSupported() {
    return false;
  }
}
