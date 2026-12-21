package datadog.trace.civisibility.ci;

import static datadog.trace.civisibility.ci.CodefreshInfo.CODEFRESH;

import java.util.HashMap;
import java.util.Map;

class CodefreshInfoTest extends CITagsProviderTest {

  @Override
  String getProviderName() {
    return CodefreshInfo.CODEFRESH_PROVIDER_NAME;
  }

  @Override
  Map<String, String> buildRemoteGitInfoEmpty() {
    Map<String, String> map = new HashMap<>();
    map.put(CODEFRESH, "true");
    return map;
  }

  @Override
  Map<String, String> buildRemoteGitInfoMismatchLocalGit() {
    Map<String, String> map = buildRemoteGitInfoEmpty();
    map.put(CodefreshInfo.CF_REVISION, REMOTE_COMMIT_SHA);
    return map;
  }

  @Override
  boolean isWorkspaceAwareCi() {
    return false;
  }
}
