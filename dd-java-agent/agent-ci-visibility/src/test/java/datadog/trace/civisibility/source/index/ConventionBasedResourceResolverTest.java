package datadog.trace.civisibility.source.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import com.google.common.jimfs.Configuration;
import com.google.common.jimfs.Jimfs;
import datadog.trace.api.Config;
import java.nio.file.FileSystem;
import java.nio.file.Path;
import org.tabletest.junit.TableTest;

class ConventionBasedResourceResolverTest {
  @TableTest({
      "scenario        | path                                             | "
      + "expectedResourceRoot    ",
      "groovy feature  | /root/src/test/groovy/features/MyFeature.feature | "
      + "/root/src/test/groovy   ",
      "java properties | /root/src/main/java/junit.properties             | "
      + "/root/src/main/java     ",
      "resources json  | /root/src/main/resources/my/package/fixture.json | "
      + "/root/src/main/resources"
  })
  void testResourceRootResolution(String path, String expectedResourceRoot) {
    FileSystem fileSystem = Jimfs.newFileSystem(Configuration.unix());
    Path resourcePath = fileSystem.getPath(path);
    // when
    ConventionBasedResourceResolver resourceResolver = new ConventionBasedResourceResolver(
        fileSystem,
        Config.get().getCiVisibilityResourceFolderNames()
    );
    Path resourceRoot = resourceResolver.getResourceRoot(resourcePath);
    // then
    assertEquals(fileSystem.getPath(expectedResourceRoot), resourceRoot);
  }
}
