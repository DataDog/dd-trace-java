package datadog.trace.civisibility.source.index;

import datadog.trace.api.civisibility.domain.Language;
import java.io.BufferedReader;
import java.io.IOException;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class PackageResolverImpl implements PackageResolver {

  private static final Logger log = LoggerFactory.getLogger(PackageResolverImpl.class);

  private static final String PACKAGE_KEYWORD = "package";
  private final FileSystem fileSystem;

  public PackageResolverImpl(FileSystem fileSystem) {
    this.fileSystem = fileSystem;
  }

  /**
   * Given a path to a source file, returns its package path.
   *
   * <p>The implementation of this method is rather naive: it does not actually parse the file, nor
   * does it build an AST.
   *
   * <p>It simply looks for a line, that contains the <code>package</code> keyword and extracts the
   * part that goes after it and until the nearest <code>;</code> character (for non-Java files,
   * until the first character that cannot be part of a package name), then verifies that the
   * extracted part looks plausible by checking the actual file path.
   *
   * @return the package path or <code>null</code> if the file is in the default package
   */
  @Nullable
  @Override
  public Path getPackage(Path sourceFile) throws IOException {
    Language language = Language.getByFileName(sourceFile.getFileName().toString());
    Path folder = sourceFile.getParent();
    try (BufferedReader br = Files.newBufferedReader(sourceFile)) {
      String line;
      while ((line = br.readLine()) != null) {
        int packageDeclarationStart = line.indexOf(PACKAGE_KEYWORD);
        if (packageDeclarationStart == -1) {
          continue;
        }

        int charAfterPackageKeyword = packageDeclarationStart + PACKAGE_KEYWORD.length();
        if (charAfterPackageKeyword >= line.length()
            || !Character.isWhitespace(line.charAt(charAfterPackageKeyword))) {
          // "package" keyword is not followed by a whitespace
          continue;
        }

        int lineLength = line.length();
        int packageNameStart = packageDeclarationStart + PACKAGE_KEYWORD.length();
        while (packageNameStart < lineLength
            && Character.isWhitespace(line.charAt(packageNameStart))) {
          packageNameStart++;
        }

        int packageNameEnd;
        if (language == Language.JAVA) {
          // the folder check below relies on comments yielding a name that cannot match
          int semicolon = line.indexOf(';', packageNameStart);
          packageNameEnd = semicolon == -1 ? lineLength : semicolon;
        } else {
          // the name can be followed by ';', by '{' (Scala packaging) or by a comment
          packageNameEnd = packageNameStart;
          while (packageNameEnd < lineLength) {
            int codePoint = line.codePointAt(packageNameEnd);
            if (!isPackageNameChar(codePoint)) {
              break;
            }
            packageNameEnd += Character.charCount(codePoint);
          }
        }

        String packageName = line.substring(packageNameStart, packageNameEnd);
        if (packageName.isEmpty()
            // a leading dot would resolve to an absolute path
            || packageName.charAt(0) == '.'
            // a Scala package object (package object foo) does not declare the package of the file
            || (language == Language.SCALA && "object".equals(packageName))) {
          continue;
        }

        Path packagePath;
        try {
          packagePath =
              fileSystem.getPath(packageName.replace('.', fileSystem.getSeparator().charAt(0)));
        } catch (InvalidPathException e) {
          log.debug("Invalid package {} found for source file {}", packageName, sourceFile, e);
          continue;
        }

        // we only do the "sanity check" for Java, as with the other languages
        // it is possible to have package that does not correspond to folder
        if (language != Language.JAVA || folder.endsWith(packagePath)) {
          return packagePath;
        }
      }
    }

    // apparently there is no package declaration - class is located in the default package
    return null;
  }

  private static boolean isPackageNameChar(int codePoint) {
    return codePoint == '.' || Character.isJavaIdentifierPart(codePoint);
  }
}
