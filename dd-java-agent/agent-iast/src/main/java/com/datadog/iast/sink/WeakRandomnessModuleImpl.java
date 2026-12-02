package com.datadog.iast.sink;

import com.datadog.iast.Dependencies;
import com.datadog.iast.model.VulnerabilityType;
import datadog.trace.api.GenericClassValue;
import datadog.trace.api.iast.sink.WeakRandomnessModule;
import java.util.Locale;
import javax.annotation.Nonnull;

public class WeakRandomnessModuleImpl extends SinkModuleBase implements WeakRandomnessModule {

  /**
   * Skip vulnerabilities on {@link java.security.SecureRandom} or any impl that contains secure in
   * the name
   */
  private static final ClassValue<Boolean> SECURED_INSTANCE =
      GenericClassValue.of(
          instance -> instance.getSimpleName().toLowerCase(Locale.ROOT).contains("secure"));

  public WeakRandomnessModuleImpl(final Dependencies dependencies) {
    super(dependencies);
  }

  @Override
  public void onWeakRandom(@Nonnull final Class<?> instance) {
    if (SECURED_INSTANCE.get(instance)) {
      return;
    }
    report(VulnerabilityType.WEAK_RANDOMNESS, instance.getName());
  }
}
