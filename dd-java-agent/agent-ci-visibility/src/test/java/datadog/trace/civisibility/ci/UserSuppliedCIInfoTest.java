package datadog.trace.civisibility.ci;

import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;

class UserSuppliedCIInfoTest extends CITagsProviderTest {
  @TempDir
  Path emptyWorkspace;

  @Override
  Path getCiSpecWorkspacePath() {
    return emptyWorkspace;
  }

  @Override
  String getProviderName() {
    return "usersupplied";
  }

  @Override
  boolean isCi() {
    return false;
  }
}
