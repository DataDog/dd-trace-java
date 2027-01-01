package datadog.trace.instrumentation.springsecurity7;

import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;

/**
 * Spring Security 7 calls exercised by {@link SpringSecurity7UserNotFoundTest}.
 *
 * <p>Kept out of the test class so that Spring classes are not loaded when JUnit discovers the test
 * class, which happens before the agent is installed: classes loaded that early are never
 * transformed.
 */
final class SpringSecurity7Logins {

  private SpringSecurity7Logins() {}

  /**
   * Authenticates through a {@link DaoAuthenticationProvider} backed by an {@link
   * InMemoryUserDetailsManager} knowing only {@code admin}, whose {@code loadUserByUsername} throws
   * {@code UsernameNotFoundException.fromUsername(...)} for unknown users.
   *
   * @return whether the authentication failed
   */
  static boolean failsToLogin(String username, String password) {
    InMemoryUserDetailsManager users =
        new InMemoryUserDetailsManager(
            User.withUsername("admin").password("{noop}admin").roles("USER").build());
    AuthenticationManager manager = new ProviderManager(new DaoAuthenticationProvider(users));
    try {
      manager.authenticate(UsernamePasswordAuthenticationToken.unauthenticated(username, password));
      return false;
    } catch (AuthenticationException e) {
      return true;
    }
  }
}
