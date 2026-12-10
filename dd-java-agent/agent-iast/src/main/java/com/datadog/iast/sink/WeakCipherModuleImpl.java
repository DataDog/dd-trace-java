package com.datadog.iast.sink;

import com.datadog.iast.Dependencies;
import com.datadog.iast.model.Evidence;
import com.datadog.iast.model.VulnerabilityType;
import datadog.trace.api.Config;
import datadog.trace.api.iast.sink.WeakCipherModule;
import java.util.Locale;
import javax.annotation.Nonnull;

public class WeakCipherModuleImpl extends SinkModuleBase implements WeakCipherModule {

  private Config config;

  public WeakCipherModuleImpl(final Dependencies dependencies) {
    super(dependencies);
    config = dependencies.getConfig();
  }

  @Override
  public void onCipherAlgorithm(@Nonnull final String algorithm) {
    final String algorithmId = normalize(algorithm);
    if (!config.getIastWeakCipherAlgorithms().matcher(algorithmId).matches()) {
      return;
    }
    report(VulnerabilityType.WEAK_CIPHER, new Evidence(algorithm));
  }

  /**
   * Strips what {@code Cipher.getInstance} ignores, so it cannot bypass the pattern: it trims each
   * transformation part and, before JDK 21, skips leading '/' delimiters. {@code KeyGenerator} and
   * {@code SecretKeyFactory} do not trim, so a padded name there throws after being reported.
   */
  private static String normalize(final String algorithm) {
    int start = 0;
    int end = algorithm.length();
    while (start < end && (algorithm.charAt(start) <= ' ' || algorithm.charAt(start) == '/')) {
      start++;
    }
    while (end > start && algorithm.charAt(end - 1) <= ' ') {
      end--;
    }
    return algorithm.substring(start, end).toUpperCase(Locale.ROOT);
  }
}
