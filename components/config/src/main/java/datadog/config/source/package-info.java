/**
 * Sources of raw configuration values.
 *
 * <p>A {@link ConfigSource} returns the raw value of a key from its declaration name, in
 * environment variable form, and the {@linkplain datadog.config.ConfigOrigin origin} of its values.
 * The sources of this package read the environment variables, the system properties, {@link
 * java.util.Properties} and maps, and each takes a snapshot when it is created.
 *
 * <p>The property sources index their names once, by declaration name: separators ({@code .},
 * {@code -}, {@code _}) and case do not matter. When several names give the same declaration name,
 * the first in lexicographic order wins and the others are reported as {@linkplain
 * datadog.config.ConfigDiagnostics#ambiguousSpelling ambiguous spellings}. The system properties
 * source can also refuse some declaration names, whatever their spelling.
 */
@ParametersAreNonnullByDefault
package datadog.config.source;

import javax.annotation.ParametersAreNonnullByDefault;
