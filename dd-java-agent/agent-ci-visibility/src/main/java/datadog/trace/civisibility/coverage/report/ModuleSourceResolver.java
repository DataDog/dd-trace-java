package datadog.trace.civisibility.coverage.report;

import datadog.trace.civisibility.source.index.PackageResolver;
import java.io.File;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Resolves the source files of one build module (as JaCoCo names them: package path and file name)
 * to paths relative to the repository root, using the module's own source roots.
 *
 * <p>A file is resolved only if it is found in one of the module's source roots, so a class is
 * never attributed to a same-named file of another module. Files outside their package folder
 * (allowed in Kotlin, Scala and Groovy) are found by file name and package declaration. Files that
 * can't be resolved (typically generated sources) are left out.
 */
final class ModuleSourceResolver {

  private static final Logger LOGGER = LoggerFactory.getLogger(ModuleSourceResolver.class);

  private final List<Path> sourceRoots;
  @Nullable private final Path repoRoot;
  private final PackageResolver packageResolver;

  /** Lazily built index of the files in the module's source roots, by file name. */
  @Nullable private Map<String, List<Path>> filesByName;

  ModuleSourceResolver(
      Collection<File> sourceRoots, @Nullable String repoRoot, PackageResolver packageResolver) {
    Set<Path> uniqueRoots = new LinkedHashSet<>(sourceRoots.size());
    for (File sourceRoot : sourceRoots) {
      if (sourceRoot.isDirectory()) {
        uniqueRoots.add(normalize(sourceRoot.toPath()));
      }
    }
    this.sourceRoots = new ArrayList<>(uniqueRoots);
    this.repoRoot = repoRoot != null ? normalize(new File(repoRoot).toPath()) : null;
    this.packageResolver = packageResolver;
  }

  /**
   * @param packagePath package path as JaCoCo reports it, with '/' separators (empty for the
   *     default package)
   * @param fileName source file name as recorded in the class file
   * @return the path of the source file relative to the repository root, with '/' separators, or
   *     <code>null</code> if it can't be resolved unambiguously
   */
  @Nullable
  String resolve(@Nonnull String packagePath, @Nonnull String fileName) {
    if (repoRoot == null) {
      return null;
    }

    Path directMatch = null;
    for (Path sourceRoot : sourceRoots) {
      Path candidate =
          packagePath.isEmpty()
              ? sourceRoot.resolve(fileName)
              : sourceRoot.resolve(packagePath).resolve(fileName);
      if (Files.isRegularFile(candidate)) {
        Path normalizedCandidate = normalize(candidate);
        if (directMatch != null && !directMatch.equals(normalizedCandidate)) {
          LOGGER.debug(
              "Source file {}/{} matches several files: {}, {}",
              packagePath,
              fileName,
              directMatch,
              normalizedCandidate);
          return null;
        }
        directMatch = normalizedCandidate;
      }
    }
    if (directMatch != null) {
      return relativize(directMatch);
    }

    // fallback for files that are not in their package folder
    List<Path> sameName = getFilesByName().get(fileName);
    if (sameName == null) {
      return null;
    }
    Path match = null;
    for (Path candidate : sameName) {
      if (declaresPackage(candidate, packagePath)) {
        if (match != null && !match.equals(candidate)) {
          LOGGER.debug(
              "Source file {}/{} matches several files: {}, {}",
              packagePath,
              fileName,
              match,
              candidate);
          return null;
        }
        match = candidate;
      }
    }
    return match != null ? relativize(match) : null;
  }

  private boolean declaresPackage(Path file, String packagePath) {
    try {
      Path declaredPackage = packageResolver.getPackage(file);
      String declared =
          declaredPackage != null
              ? declaredPackage.toString().replace(File.separatorChar, '/')
              : "";
      return declared.equals(packagePath);
    } catch (Exception e) {
      LOGGER.debug("Could not read package of {}", file, e);
      return false;
    }
  }

  @Nullable
  private String relativize(Path file) {
    if (repoRoot == null || !file.startsWith(repoRoot)) {
      return null;
    }
    String relativePath = repoRoot.relativize(file).toString();
    return File.separatorChar == '/' ? relativePath : relativePath.replace(File.separatorChar, '/');
  }

  private Map<String, List<Path>> getFilesByName() {
    if (filesByName == null) {
      Map<String, List<Path>> index = new HashMap<>();
      for (Path sourceRoot : sourceRoots) {
        try {
          Files.walkFileTree(
              sourceRoot,
              new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                  index
                      .computeIfAbsent(file.getFileName().toString(), k -> new ArrayList<>())
                      .add(file);
                  return FileVisitResult.CONTINUE;
                }
              });
        } catch (IOException e) {
          LOGGER.debug("Could not index source root {}", sourceRoot, e);
        }
      }
      filesByName = index;
    }
    return filesByName;
  }

  private static Path normalize(Path path) {
    Path absolute = path.toAbsolutePath().normalize();
    try {
      // resolve symlinks so that source roots and the repository root are comparable
      return absolute.toRealPath();
    } catch (IOException e) {
      return absolute;
    }
  }
}
