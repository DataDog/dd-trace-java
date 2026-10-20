package datadog.trace.instrumentation.springweb6.normalizedroute;

import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Route shapes that need presence logic, on the default PathPatternParser.
 *
 * <p>excludeName covers the Boot 3 (autoconfigure.security.servlet) and Boot 4
 * (security.autoconfigure) security auto-configurations.
 */
@SpringBootApplication(
    excludeName = {
      "org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration",
      "org.springframework.boot.autoconfigure.security.servlet.SecurityFilterAutoConfiguration",
      "org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration",
      "org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration",
      "org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterAutoConfiguration",
      "org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration",
      "org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration"
    })
public class NormalizedRouteAppConfig {}
