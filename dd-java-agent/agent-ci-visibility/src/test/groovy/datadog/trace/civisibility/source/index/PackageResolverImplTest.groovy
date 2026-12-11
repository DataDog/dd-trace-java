package datadog.trace.civisibility.source.index

import com.google.common.jimfs.Configuration
import com.google.common.jimfs.Jimfs
import spock.lang.Specification

import java.nio.file.Files

class PackageResolverImplTest extends Specification {

  def "test source root resolution: #path"() {
    setup:
    def fileSystem = Jimfs.newFileSystem(Configuration.unix())
    def javaFilePath = fileSystem.getPath(path)

    Files.createDirectories(javaFilePath.getParent())
    Files.write(javaFilePath, contents.getBytes())

    when:
    def packageResolver = new PackageResolverImpl(fileSystem)
    def packagePath = packageResolver.getPackage(javaFilePath)

    then:
    packagePath == (expectedPackageName != null ? fileSystem.getPath(expectedPackageName) : null)

    where:
    path                             | contents                                      | expectedPackageName
    "/root/src/MyClass.java"         | CLASS_IN_DEFAULT_PACKAGE                      | null
    "/root/src/foo/bar/MyClass.java" | CLASS_IN_FOO_BAR_PACKAGE                      | "foo/bar"
    "/root/src/foo/bar/MyClass.java" | BLANK_LINES_BEFORE_PACKAGE                    | "foo/bar"
    "/root/src/foo/bar/MyClass.java" | SPACES_BEFORE_PACKAGE                         | "foo/bar"
    "/root/src/foo/bar/MyClass.java" | COMMENT_BEFORE_PACKAGE                        | "foo/bar"
    "/root/src/foo/bar/MyClass.java" | COMMENT_WITH_KEYWORD_BEFORE_PACKAGE           | "foo/bar"
    "/root/src/foo/bar/MyClass.java" | MULTILINE_COMMENT_BEFORE_PACKAGE              | "foo/bar"
    "/root/src/foo/bar/MyClass.java" | MULTILINE_COMMENT_WITH_KEYWORD_BEFORE_PACKAGE | "foo/bar"
    "/root/src/foo/bar/MyClass.java" | COMMENT_WITH_FOLDER_NAME_BEFORE_PACKAGE       | "foo/bar"
    "/root/src/MyClass.scala"        | SCALA_PACKAGE                                 | "foo/bar"
    "/root/src/MyClass.scala"        | SCALA_PACKAGING                               | "foo/bar"
    "/root/src/MyClass.scala"        | SCALA_PACKAGE_WITH_TRAILING_COMMENT           | "foo/bar"
    "/root/src/package.scala"        | SCALA_PACKAGE_OBJECT                          | null
    "/root/src/MyClass.scala"        | SCALA_COMMENT_WITH_DOTS_BEFORE_PACKAGE        | "foo/bar"
  }

  private static final String CLASS_IN_DEFAULT_PACKAGE =
  "public class MyClass {}"

  private static final String CLASS_IN_FOO_BAR_PACKAGE =
  "package foo.bar;\n" +
  "public class MyClass {}"

  private static final String BLANK_LINES_BEFORE_PACKAGE =
  "\n\n" +
  "package foo.bar;\n" +
  "public class MyClass {}"

  private static final String SPACES_BEFORE_PACKAGE =
  "      package    foo.bar;\n" +
  "public class MyClass {}"

  private static final String COMMENT_BEFORE_PACKAGE =
  "// this is a comment \n" +
  "package foo.bar;\n" +
  "public class MyClass {}"

  private static final String COMMENT_WITH_KEYWORD_BEFORE_PACKAGE =
  "// this is a comment with package bar.baz; \n" +
  "package foo.bar;\n" +
  "public class MyClass {}"

  private static final String MULTILINE_COMMENT_BEFORE_PACKAGE =
  "/* \n" +
  " * this is a multiline comment \n" +
  " */ \n" +
  "package foo.bar;\n" +
  "public class MyClass {}"

  private static final String MULTILINE_COMMENT_WITH_KEYWORD_BEFORE_PACKAGE =
  "/* \n" +
  " * this is a multiline comment with package bar.baz; \n" +
  " */ \n" +
  "package foo.bar;\n" +
  "public class MyClass {}"

  private static final String COMMENT_WITH_FOLDER_NAME_BEFORE_PACKAGE =
  "// package bar contains helpers\n" +
  "package foo.bar;\n" +
  "public class MyClass {}"

  private static final String SCALA_PACKAGE =
  "package foo.bar\n" +
  "class MyClass"

  private static final String SCALA_PACKAGING =
  "package foo.bar {\n" +
  "  class MyClass\n" +
  "}"

  private static final String SCALA_PACKAGE_WITH_TRAILING_COMMENT =
  "package foo.bar // this is a comment\n" +
  "class MyClass"

  private static final String SCALA_PACKAGE_OBJECT =
  "package object bar {}"

  private static final String SCALA_COMMENT_WITH_DOTS_BEFORE_PACKAGE =
  "// start with package ... before the imports\n" +
  "package foo.bar\n" +
  "class MyClass"
}
