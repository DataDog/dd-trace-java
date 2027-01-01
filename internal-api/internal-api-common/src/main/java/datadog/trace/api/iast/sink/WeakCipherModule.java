package datadog.trace.api.iast.sink;

import datadog.trace.api.iast.IastModule;
import javax.annotation.Nonnull;

public interface WeakCipherModule extends IastModule {
  /**
   * Algorithm name passed to {@code KeyGenerator} or {@code SecretKeyFactory}, used as is.
   */
  void onCipherAlgorithm(@Nonnull String algorithm);

  /**
   * Transformation passed to {@code Cipher.getInstance}, which normalizes it before lookup.
   */
  void onCipherTransformation(@Nonnull String transformation);
}
