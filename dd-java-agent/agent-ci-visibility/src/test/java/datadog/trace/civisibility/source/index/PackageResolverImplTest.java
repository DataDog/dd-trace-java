package datadog.trace.civisibility.source.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import com.google.common.jimfs.Configuration;
import com.google.common.jimfs.Jimfs;
import java.io.IOException;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.Path;
import org.tabletest.junit.TableTest;

class PackageResolverImplTest {
  @TableTest({
      "scenario                                 | path                           | "
      + "contents                                      | expectedPackageName",
      "class in default package                 | /root/src/MyClass.java         | CLASS_"
      + "IN_DEFAULT_PACKAGE                      |                    ",
      "class in foo.bar package                 | /root/src/foo/bar/MyClass.java | CLASS_"
      + "IN_FOO_BAR_PACKAGE                      | foo/bar            ",
      "blank lines before package               | /root/src/foo/bar/MyClass.java | BLANK_"
      + "LINES_BEFORE_PACKAGE                    | foo/bar            ",
      "spaces before package                    | /root/src/foo/bar/MyClass.java | "
      + "SPACES_BEFORE_PACKAGE                         | foo/bar            ",
      "comment before package                   | /root/src/foo/bar/MyClass.java | "
      + "COMMENT_BEFORE_PACKAGE                        | foo/bar            ",
      "comment with keyword before package      | /root/src/foo/bar/MyClass.java | "
      + "COMMENT_WITH_KEYWORD_BEFORE_PACKAGE           | foo/bar            ",
      "multiline comment before package         | /root/src/foo/bar/MyClass.java | "
      + "MULTILINE_COMMENT_BEFORE_PACKAGE              | foo/bar            ",
      "multiline comment with keyword before it | /root/src/foo/bar/MyClass.java | "
      + "MULTILINE_COMMENT_WITH_KEYWORD_BEFORE_PACKAGE | foo/bar            ",
      "comment with folder name before package  | /root/src/foo/bar/MyClass.java | "
      + "COMMENT_WITH_FOLDER_NAME_BEFORE_PACKAGE       | foo/bar            ",
      "scala package                            | /root/src/MyClass.scala        | SCALA_"
      + "PACKAGE                                 | foo/bar            ",
      "scala packaging                          | /root/src/MyClass.scala        | SCALA_"
      + "PACKAGING                               | foo/bar            ",
      "scala package with trailing comment      | /root/src/MyClass.scala        | SCALA_"
      + "PACKAGE_WITH_TRAILING_COMMENT           | foo/bar            ",
      "scala package object                     | /root/src/package.scala        | SCALA_"
      + "PACKAGE_OBJECT                          |                    ",
      "scala comment with dots before package   | /root/src/MyClass.scala        | SCALA_"
      + "COMMENT_WITH_DOTS_BEFORE_PACKAGE        | foo/bar            "
  })
  void testSourceRootResolution(String path, SourceContents contents, String expectedPackageName)
      throws IOException {
    FileSystem fileSystem = Jimfs.newFileSystem(Configuration.unix());
    Path javaFilePath = fileSystem.getPath(path);

    Files.createDirectories(javaFilePath.getParent());
    Files.write(javaFilePath, contents.text.getBytes());
    // when
    PackageResolverImpl packageResolver = new PackageResolverImpl(fileSystem);
    Path packagePath = packageResolver.getPackage(javaFilePath);
    // then
    Path expectedPackagePath =
        expectedPackageName != null ? fileSystem.getPath(expectedPackageName) : null;
    assertEquals(expectedPackagePath, packagePath);
  }

  enum SourceContents {
    CLASS_IN_DEFAULT_PACKAGE("public class MyClass {}"),
    CLASS_IN_FOO_BAR_PACKAGE("package foo.bar;\n" + "public class MyClass {}"),
    BLANK_LINES_BEFORE_PACKAGE("\n\n" + "package foo.bar;\n" + "public class MyClass {}"),
    SPACES_BEFORE_PACKAGE("      package    foo.bar;\n" + "public class MyClass {}"),
    COMMENT_BEFORE_PACKAGE(
        "// this is a comment \n" + "package foo.bar;\n" + "public class MyClass {}"
    ),
    COMMENT_WITH_KEYWORD_BEFORE_PACKAGE(
        "// this is a comment with package bar.baz; \n"
        + "package foo.bar;\n"
        + "public class MyClass {}"
    ),
    MULTILINE_COMMENT_BEFORE_PACKAGE(
        "/* \n"
        + " * this is a multiline comment \n"
        + " */ \n"
        + "package foo.bar;\n"
        + "public class MyClass {}"
    ),
    MULTILINE_COMMENT_WITH_KEYWORD_BEFORE_PACKAGE(
        "/* \n"
        + " * this is a multiline comment with package bar.baz; \n"
        + " */ \n"
        + "package foo.bar;\n"
        + "public class MyClass {}"
    ),
    COMMENT_WITH_FOLDER_NAME_BEFORE_PACKAGE(
        "// package bar contains helpers\n" + "package foo.bar;\n" + "public class MyClass {}"
    ),
    SCALA_PACKAGE("package foo.bar\n" + "class MyClass"),
    SCALA_PACKAGING("package foo.bar {\n" + "  class MyClass\n" + "}"),
    SCALA_PACKAGE_WITH_TRAILING_COMMENT("package foo.bar // this is a comment\n"
        + "class MyClass"),
    SCALA_PACKAGE_OBJECT("package object bar {}"),
    SCALA_COMMENT_WITH_DOTS_BEFORE_PACKAGE(
        "// start with package ... before the imports\n" + "package foo.bar\n" + "class MyClass"
    );
    final String text;

    SourceContents(String text) {
      this.text = text;
    }
  }
}
