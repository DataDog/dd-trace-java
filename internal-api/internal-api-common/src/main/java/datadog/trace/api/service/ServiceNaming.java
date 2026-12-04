package datadog.trace.api.service;

import static datadog.config.ConfigOrigin.ENV;
import static datadog.trace.api.ConfigDefaults.DEFAULT_SERVICE_NAME;
import static datadog.trace.api.ConfigSetting.NON_DEFAULT_SEQ_ID;
import static datadog.trace.api.config.GeneralConfig.SERVICE_NAME;

import datadog.config.ConfigReporter;
import datadog.trace.api.env.CapturedEnvironment;
import javax.annotation.Nullable;

/**
 * Gives the service name from the configured service identity and the detected environment: the
 * configured name, else the detected one, else {@value
 * datadog.trace.api.ConfigDefaults#DEFAULT_SERVICE_NAME}.
 */
public final class ServiceNaming {
  static final String SERVICE_KEY = "DD_SERVICE";

  private final ServiceIdentityConfig identity;
  @Nullable private final String detectedServiceName;
  private final String serviceName;

  /**
   * Creates the service naming, and reports the detected service name to telemetry when it is the
   * one in use.
   *
   * @param identity the configured service identity
   * @param environment the detected environment, which gives the Azure App Service site name, the
   *     native image name, the jar name or the main class
   * @param reporter the receiver of configuration telemetry
   */
  public ServiceNaming(
      ServiceIdentityConfig identity, CapturedEnvironment environment, ConfigReporter reporter) {
    this(identity, environment.getProperties().get(SERVICE_NAME), reporter);
  }

  ServiceNaming(
      ServiceIdentityConfig identity,
      @Nullable String detectedServiceName,
      ConfigReporter reporter) {
    this.identity = identity;
    this.detectedServiceName = detectedServiceName;
    String configured = identity.configuredServiceName();
    if (configured != null) {
      this.serviceName = configured;
    } else if (detectedServiceName != null) {
      this.serviceName = detectedServiceName;
      // TODO(CFG-19) Pick the origin of the detected name with the telemetry owners (Q27)
      reporter.report(SERVICE_KEY, detectedServiceName, ENV, NON_DEFAULT_SEQ_ID, null, false);
    } else {
      this.serviceName = DEFAULT_SERVICE_NAME;
    }
  }

  /**
   * Returns the service name: the configured one, else the detected one, else the default.
   *
   * @return the service name
   */
  public String serviceName() {
    return this.serviceName;
  }

  /**
   * Tells whether the user set the service name.
   *
   * @return {@code true} if the user set the service name
   * @see ServiceIdentityConfig#serviceNameSetByUser()
   */
  public boolean serviceNameSetByUser() {
    return this.identity.serviceNameSetByUser();
  }

  /**
   * Returns the detected service name, whatever the user configured.
   *
   * @return the detected service name, or {@code null} if none is detected
   */
  @Nullable
  public String detectedServiceName() {
    return this.detectedServiceName;
  }
}
