package datadog.trace.civisibility.ci;

import static datadog.trace.civisibility.ci.AwsCodePipelineInfo.AWS_CODEPIPELINE;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

class AwsCodePipelineInfoTest extends CITagsProviderTest {

  @Override
  String getProviderName() {
    return AwsCodePipelineInfo.AWS_CODEPIPELINE_PROVIDER_NAME;
  }

  @Override
  Map<String, String> buildRemoteGitInfoEmpty() {
    Map<String, String> map = new HashMap<>();
    map.put(AWS_CODEPIPELINE, "codepipeline");
    return map;
  }

  @Override
  Map<String, String> buildRemoteGitInfoMismatchLocalGit() {
    Map<String, String> map = new HashMap<>();
    map.put(AWS_CODEPIPELINE, "codepipeline");
    return map;
  }

  @Override
  Path getWorkspacePath() {
    return null;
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
