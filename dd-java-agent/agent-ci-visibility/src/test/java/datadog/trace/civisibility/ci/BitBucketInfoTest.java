package datadog.trace.civisibility.ci;

import static datadog.trace.civisibility.ci.BitBucketInfo.BITBUCKET;
import static datadog.trace.civisibility.ci.BitBucketInfo.BITBUCKET_WORKSPACE_PATH;

import java.util.HashMap;
import java.util.Map;

class BitBucketInfoTest extends CITagsProviderTest {

  @Override
  String getProviderName() {
    return BitBucketInfo.BITBUCKET_PROVIDER_NAME;
  }

  @Override
  Map<String, String> buildRemoteGitInfoEmpty() {
    Map<String, String> map = new HashMap<>();
    map.put(BITBUCKET, "true");
    map.put(BITBUCKET_WORKSPACE_PATH, localFSGitWorkspace);
    return map;
  }

  @Override
  Map<String, String> buildRemoteGitInfoMismatchLocalGit() {
    Map<String, String> map = new HashMap<>();
    map.put(BITBUCKET, "true");
    map.put(BITBUCKET_WORKSPACE_PATH, localFSGitWorkspace);
    map.put(BitBucketInfo.BITBUCKET_GIT_COMMIT, "0000000000000000000000000000000000000000");
    return map;
  }
}
