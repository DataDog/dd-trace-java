package datadog.trace.api.civisibility;

import static datadog.config.Lifecycle.BUILD_TIME;
import static datadog.config.internal.ValueParsing.parseList;
import static java.util.Arrays.asList;
import static java.util.Collections.emptyList;
import static java.util.Collections.unmodifiableList;

import datadog.config.ConfigGroup;
import datadog.config.ConfigGroupKey;
import datadog.config.ConfigKey;
import datadog.config.Derived;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The CI Visibility code coverage settings: the per-test and line coverage, the packages they
 * cover, and the coverage report. The line coverage switch decides whether the JaCoCo
 * instrumentations are applied, so it is build-time.
 */
@ConfigGroup
public abstract class CiVisibilityCoverageConfig {
  private static final Logger log = LoggerFactory.getLogger(CiVisibilityCoverageConfig.class);
  private static final int MAX_FLAGS = 32;
  private static final Pattern COLON = Pattern.compile(":");

  /** The key of the CI Visibility code coverage settings, to load them from a config. */
  public static final ConfigGroupKey<CiVisibilityCoverageConfig>
      CI_VISIBILITY_COVERAGE_CONFIG_DESC = CiVisibilityCoverageConfigDescriptor.INSTANCE;

  @ConfigKey(value = "DD_CIVISIBILITY_CODE_COVERAGE_LINES_ENABLED", lifecycle = BUILD_TIME)
  @Nullable
  abstract Boolean configuredLinesEnabled();

  /**
   * Tells whether the per-test code coverage is collected.
   *
   * @return whether the code coverage is enabled
   */
  @ConfigKey("DD_CIVISIBILITY_CODE_COVERAGE_ENABLED")
  public abstract boolean enabled();

  /**
   * Returns the folder where the coverage reports are dumped.
   *
   * @return the folder, or {@code null} for no dump
   */
  @ConfigKey("DD_CIVISIBILITY_CODE_COVERAGE_REPORT_DUMP_DIR")
  @Nullable
  public abstract String reportDumpDir();

  // TODO(CFG-2) Bind the list as List<String> and drop the derived value once the configuration
  //  registry declares it as an array instead of a string.
  @ConfigKey("DD_CODE_COVERAGE_FLAGS")
  @Nullable
  abstract String configuredFlags();

  @ConfigKey("DD_CIVISIBILITY_CODE_COVERAGE_INCLUDES")
  abstract String configuredIncludes();

  @ConfigKey("DD_CIVISIBILITY_CODE_COVERAGE_EXCLUDES")
  abstract String configuredExcludes();

  /**
   * Returns the largest number of root packages that the coverage covers by default.
   *
   * @return the number of packages
   */
  @ConfigKey("DD_CIVISIBILITY_CODE_COVERAGE_ROOT_PACKAGES_LIMIT")
  public abstract int rootPackagesLimit();

  /**
   * Tells whether the coverage reports are uploaded.
   *
   * @return whether the report upload is enabled
   */
  @ConfigKey("DD_CIVISIBILITY_CODE_COVERAGE_REPORT_UPLOAD_ENABLED")
  public abstract boolean reportUploadEnabled();

  /**
   * Tells whether the line coverage is explicitly enabled.
   *
   * @return whether the line coverage is enabled
   */
  @Derived
  public boolean linesEnabled() {
    return Boolean.TRUE.equals(configuredLinesEnabled());
  }

  /**
   * Tells whether the line coverage is explicitly disabled.
   *
   * @return whether the line coverage is disabled
   */
  @Derived
  public boolean linesDisabled() {
    return Boolean.FALSE.equals(configuredLinesEnabled());
  }

  /**
   * Returns the flags of the uploaded coverage reports.
   *
   * @return the unmodifiable non-empty flags, none if more than 32 are set
   */
  @Derived
  public List<String> flags() {
    return parseFlags(parseList(configuredFlags(), ','));
  }

  /**
   * Returns the packages that the coverage covers, in the JaCoCo format.
   *
   * @return the packages, such as {@code my.package.*}
   */
  @Derived
  public List<String> includes() {
    return asList(COLON.split(configuredIncludes()));
  }

  /**
   * Returns the packages that the coverage does not cover, in the JaCoCo format.
   *
   * @return the packages, such as {@code my.package.*}
   */
  @Derived
  public List<String> excludes() {
    return asList(COLON.split(configuredExcludes()));
  }

  @Derived
  String[] includedPackagePrefixes() {
    return toPackagePrefixes(includes());
  }

  @Derived
  String[] excludedPackagePrefixes() {
    return toPackagePrefixes(excludes());
  }

  /**
   * Returns the prefixes of the classes that the coverage covers.
   *
   * @return a new array of the class name prefixes, such as {@code my/package/}
   */
  public String[] includedPackages() {
    String[] prefixes = includedPackagePrefixes();
    return Arrays.copyOf(prefixes, prefixes.length);
  }

  /**
   * Returns the prefixes of the classes that the coverage does not cover.
   *
   * @return a new array of the class name prefixes, such as {@code my/package/}
   */
  public String[] excludedPackages() {
    String[] prefixes = excludedPackagePrefixes();
    return Arrays.copyOf(prefixes, prefixes.length);
  }

  /**
   * Converts packages in the JaCoCo format ({@code my.package.*}) to class name prefixes ({@code
   * my/package/}).
   *
   * @param packages the packages, in the JaCoCo format
   * @return the class name prefixes
   */
  public static String[] toPackagePrefixes(List<String> packages) {
    return packages.stream()
        .map(s -> (s.endsWith("*") ? s.substring(0, s.length() - 1) : s).replace('.', '/'))
        .toArray(String[]::new);
  }

  private static List<String> parseFlags(List<String> configuredFlags) {
    if (configuredFlags.isEmpty()) {
      return emptyList();
    }

    List<String> flags = new ArrayList<>(configuredFlags.size());
    for (String configuredFlag : configuredFlags) {
      if (!configuredFlag.isEmpty()) {
        flags.add(configuredFlag);
      }
    }

    if (flags.size() > MAX_FLAGS) {
      log.warn(
          "Cannot apply {} code coverage report flags: the maximum supported number is {}. The report will be uploaded without flags.",
          flags.size(),
          MAX_FLAGS);
      return emptyList();
    }

    return unmodifiableList(flags);
  }
}
