package datadog.trace.api.naming.v0;

import datadog.trace.api.ClassloaderConfigurationOverrides;
import datadog.trace.api.Config;
import datadog.trace.api.naming.NamingSchema;
import datadog.trace.api.remoteconfig.ServiceNameCollector;
import java.util.function.Supplier;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;

class MessagingNamingV0 implements NamingSchema.ForMessaging {

  private static class ClassloaderDependentNamingSupplier implements Supplier<String> {
    private static final ClassloaderDependentNamingSupplier INSTANCE =
        new ClassloaderDependentNamingSupplier();
    // Read on first use rather than at class initialization, which a native image can run at build
    // time
    @Nullable private volatile String configServiceName;

    @Override
    public String get() {
      final ClassloaderConfigurationOverrides.ContextualInfo contextual =
          ClassloaderConfigurationOverrides.maybeGetContextualInfo();
      if (contextual != null && contextual.getServiceName() != null) {
        final String serviceName = contextual.getServiceName();
        ServiceNameCollector.get().addService(serviceName);
        return serviceName;
      }
      return configServiceName();
    }

    private String configServiceName() {
      String serviceName = this.configServiceName;
      if (serviceName == null) {
        serviceName = Config.get().getServiceName();
        this.configServiceName = serviceName;
      }
      return serviceName;
    }
  }

  private static final Supplier<String> NULL_SUPPLIER = () -> null;

  private final boolean allowInferredServices;

  public MessagingNamingV0(final boolean allowInferredServices) {
    this.allowInferredServices = allowInferredServices;
  }

  @Nonnull
  @Override
  public String outboundOperation(@Nonnull final String messagingSystem) {
    if ("amqp".equals(messagingSystem)) {
      return "amqp.command";
    }
    return messagingSystem + ".produce";
  }

  @Override
  public Supplier<String> outboundService(
      @Nonnull final String messagingSystem, boolean useLegacyTracing) {
    return inboundService(messagingSystem, useLegacyTracing);
  }

  @Nonnull
  @Override
  public String inboundOperation(@Nonnull final String messagingSystem) {
    switch (messagingSystem) {
      case "amqp":
        return "amqp.command";
      case "sqs":
        return "aws.http";
      default:
        return messagingSystem + ".consume";
    }
  }

  @Override
  public Supplier<String> inboundService(
      @Nonnull final String messagingSystem, boolean useLegacyTracing) {
    if (allowInferredServices) {
      if (useLegacyTracing) {
        ServiceNameCollector.get().addService(messagingSystem);
        return messagingSystem::toString;
      } else if (Config.get().isJeeSplitByDeployment()) {
        // in this particular case we're narrowing the service name from the context classloader.
        // this is more expensive so we're doing only if that feature is enabled.
        return ClassloaderDependentNamingSupplier.INSTANCE;
      }
      return Config.get()::getServiceName;
    }
    return NULL_SUPPLIER;
  }

  @Override
  @Nonnull
  public Supplier<String> timeInQueueService(@Nonnull final String messagingSystem) {
    ServiceNameCollector.get().addService(messagingSystem);
    return () -> messagingSystem;
  }

  @Nonnull
  @Override
  public String timeInQueueOperation(@Nonnull String messagingSystem) {
    if ("sqs".equals(messagingSystem)) {
      return "aws.http";
    }
    return messagingSystem + ".deliver";
  }
}
