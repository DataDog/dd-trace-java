/**
 * Configuration of the tracer, read from pluggable sources.
 *
 * <p>The component reads raw values from {@linkplain datadog.config.source.ConfigSource sources}.
 * Each source looks keys up by their declaration name, in environment variable form, and tags its
 * values with a {@link ConfigOrigin} that telemetry reports.
 *
 * <p>Two interfaces receive what reading finds. A {@link ConfigReporter} receives the candidate
 * values of each key and the value in use, for telemetry. {@link ConfigDiagnostics} receives the
 * problems, such as a key set with several spellings in one source. Both ignore everything by
 * default: the component reports and logs nothing by itself.
 *
 * <p>Design constraints:
 *
 * <ul>
 *   <li>The component depends on {@code components:environment} only, and runs at premain in the
 *       bootstrap class loader of the agent: it uses no logging, {@code java.nio.file} or JMX API.
 *   <li>It holds no product logic: it reads and reports every key the same way, and the products
 *       give their keys their meaning.
 *   <li>Its sources take a snapshot when they are created, so a value does not depend on when it is
 *       read.
 * </ul>
 */
@ParametersAreNonnullByDefault
package datadog.config;

import javax.annotation.ParametersAreNonnullByDefault;
