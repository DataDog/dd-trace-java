package com.datadog.iast.sink;

import com.datadog.iast.Dependencies;
import com.datadog.iast.model.VulnerabilityType;
import datadog.environment.JavaVirtualMachine;
import datadog.trace.api.Config;
import datadog.trace.api.iast.sink.WeakCipherModule;
import java.util.Locale;
import javax.annotation.Nonnull;

public class WeakCipherModuleImpl extends SinkModuleBase implements WeakCipherModule {
  private final Config config;
  /**
   * Whether {@code Cipher.getInstance} skips leading '/' delimiters (JDK versions before 21).
   */
  private final boolean skipLeadingSlash;

  public WeakCipherModuleImpl(final Dependencies dependencies) {
    this(dependencies, !JavaVirtualMachine.isJavaVersionAtLeast(21));
  }

  WeakCipherModuleImpl(final Dependencies dependencies, final boolean skipLeadingSlash) {
    super(dependencies);
    config = dependencies.getConfig();
    this.skipLeadingSlash = skipLeadingSlash;
  }

  @Override
  public void onCipherAlgorithm(@Nonnull final String algorithm) {
    // KeyGenerator and SecretKeyFactory use the name as is, so a padded name is not normalized
    check(algorithm, algorithm.toUpperCase(Locale.ROOT));
  }

  @Override
  public void onCipherTransformation(@Nonnull final String transformation) {
    check(transformation, normalize(transformation));
  }

  private void check(final String algorithm, final String algorithmId) {
    if (!config.getIastWeakCipherAlgorithms().matcher(algorithmId).matches()) {
      return;
    }
    report(VulnerabilityType.WEAK_CIPHER, algorithm);
  }

  /**
   * Strips what {@code Cipher.getInstance} ignores, so it cannot bypass the pattern: leading '/'
   * delimiters on JDK versions before 21, then the whitespace that it trims from the algorithm.
   */
  private String normalize(final String transformation) {
    int start = 0;
    int end = transformation.length();
    if (skipLeadingSlash) {
      while (start < end && transformation.charAt(start) == '/') {
        start++;
      }
    }
    while (start < end && transformation.charAt(start) <= ' ') {
      start++;
    }
    while (end > start && transformation.charAt(end - 1) <= ' ') {
      end--;
    }
    return transformation.substring(start, end).toUpperCase(Locale.ROOT);
  }
}
