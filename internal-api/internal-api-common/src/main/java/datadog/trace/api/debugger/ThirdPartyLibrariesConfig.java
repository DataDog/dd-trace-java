package datadog.trace.api.debugger;

import static datadog.config.internal.ValueParsing.parseList;
import static java.util.Collections.unmodifiableSet;

import datadog.config.ConfigGroup;
import datadog.config.ConfigGroupKey;
import datadog.config.ConfigKey;
import datadog.config.Derived;
import java.util.LinkedHashSet;
import java.util.Set;
import javax.annotation.Nullable;

/**
 * The third-party library settings of the debugger products: the packages that are or are not
 * application code, and the identifiers of the shaded packages.
 */
@ConfigGroup
public abstract class ThirdPartyLibrariesConfig {
  /** The key of the third-party library settings, to load them from a config. */
  public static final ConfigGroupKey<ThirdPartyLibrariesConfig> THIRD_PARTY_LIBRARIES_CONFIG_DESC =
      ThirdPartyLibrariesConfigDescriptor.INSTANCE;

  /**
   * Returns the package prefixes treated as third-party code, in addition to the predefined ones.
   * {@code DD_THIRD_PARTY_DETECTION_INCLUDES} is an alias of the key.
   *
   * @return the unmodifiable package prefixes
   */
  @ConfigKey("DD_THIRD_PARTY_INCLUDES")
  public abstract Set<String> includes();

  /**
   * Returns the package prefixes treated as application code. {@code
   * DD_THIRD_PARTY_DETECTION_EXCLUDES} is an alias of the key.
   *
   * @return the unmodifiable package prefixes
   */
  @ConfigKey("DD_THIRD_PARTY_EXCLUDES")
  public abstract Set<String> excludes();

  // TODO(CFG-2) Bind the list as Set<String> and drop the derived value once the configuration
  //  registry declares it as an array instead of a string.
  @ConfigKey("DD_THIRD_PARTY_SHADING_IDENTIFIERS")
  @Nullable
  abstract String configuredShadingIdentifiers();

  /**
   * Returns the package names that mark shaded code, in addition to the predefined ones.
   *
   * @return the unmodifiable identifiers, none if unset
   */
  @Derived
  public Set<String> shadingIdentifiers() {
    return unmodifiableSet(new LinkedHashSet<>(parseList(configuredShadingIdentifiers(), ',')));
  }
}
