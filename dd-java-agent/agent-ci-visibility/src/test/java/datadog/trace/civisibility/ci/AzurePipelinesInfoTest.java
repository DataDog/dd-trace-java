package datadog.trace.civisibility.ci;

import static datadog.trace.civisibility.ci.AzurePipelinesInfo.AZURE;
import static datadog.trace.civisibility.ci.AzurePipelinesInfo.AZURE_WORKSPACE_PATH;

import java.util.HashMap;
import java.util.Map;

class AzurePipelinesInfoTest extends CITagsProviderTest {

  @Override
  String getProviderName() {
    return AzurePipelinesInfo.AZURE_PROVIDER_NAME;
  }

  @Override
  Map<String, String> buildRemoteGitInfoEmpty() {
    Map<String, String> map = new HashMap<>();
    map.put(AZURE, "true");
    map.put(AZURE_WORKSPACE_PATH, localFSGitWorkspace);
    return map;
  }

  @Override
  Map<String, String> buildRemoteGitInfoMismatchLocalGit() {
    Map<String, String> map = new HashMap<>();
    map.put(AZURE, "true");
    map.put(AZURE_WORKSPACE_PATH, localFSGitWorkspace);
    map.put(
        AzurePipelinesInfo.AZURE_BUILD_SOURCEVERSION, "0000000000000000000000000000000000000000");
    return map;
  }
}
