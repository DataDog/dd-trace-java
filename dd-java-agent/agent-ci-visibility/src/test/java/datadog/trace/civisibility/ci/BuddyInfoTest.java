package datadog.trace.civisibility.ci;

import static datadog.trace.civisibility.ci.BuddyInfo.BUDDY;

import java.util.HashMap;
import java.util.Map;

class BuddyInfoTest extends CITagsProviderTest {

  @Override
  String getProviderName() {
    return BuddyInfo.BUDDY_PROVIDER_NAME;
  }

  @Override
  Map<String, String> buildRemoteGitInfoEmpty() {
    Map<String, String> map = new HashMap<>();
    map.put(BUDDY, "true");
    return map;
  }

  @Override
  Map<String, String> buildRemoteGitInfoMismatchLocalGit() {
    Map<String, String> map = buildRemoteGitInfoEmpty();
    map.put(BuddyInfo.BUDDY_GIT_COMMIT, REMOTE_COMMIT_SHA);
    return map;
  }

  @Override
  boolean isWorkspaceAwareCi() {
    return false;
  }
}
