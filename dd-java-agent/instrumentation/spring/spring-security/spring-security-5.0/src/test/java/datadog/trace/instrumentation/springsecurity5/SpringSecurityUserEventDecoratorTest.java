package datadog.trace.instrumentation.springsecurity5;

import static datadog.trace.instrumentation.springsecurity5.SpringSecurityUserEventDecorator.DECORATE;
import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;

import datadog.trace.api.EventTracker;
import datadog.trace.api.GlobalTracer;
import datadog.trace.api.UserIdCollectionMode;
import datadog.trace.api.appsec.AppSecEventTracker;
import datadog.trace.api.telemetry.WafMetricCollector;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.userdetails.UserDetails;

class SpringSecurityUserEventDecoratorTest {

  private EventTracker previousTracker;
  private RecordingTracker tracker;

  @BeforeEach
  void setUp() {
    previousTracker = GlobalTracer.getEventTracker();
    tracker = new RecordingTracker();
    GlobalTracer.setEventTracker(tracker);
    missingUserLoginMetrics(); // discard counts left by other tests
  }

  @AfterEach
  void tearDown() {
    GlobalTracer.setEventTracker(previousTracker);
  }

  @Test
  void successFallsBackToSubmittedLoginWhenResultHasNoName() {
    Authentication submitted = new UsernamePasswordAuthenticationToken("alice@example.com", "pw");
    Authentication result =
        new UsernamePasswordAuthenticationToken(
            new NamelessUser(), null, AuthorityUtils.NO_AUTHORITIES);

    DECORATE.onLogin(submitted, null, result);

    assertEquals(singletonList("success:alice@example.com"), tracker.events);
    assertEquals(emptyList(), missingUserLoginMetrics());
  }

  @Test
  void successPrefersAuthenticatedName() {
    Authentication submitted = new UsernamePasswordAuthenticationToken("ALICE", "pw");
    Authentication result =
        new UsernamePasswordAuthenticationToken("alice", null, AuthorityUtils.NO_AUTHORITIES);

    DECORATE.onLogin(submitted, null, result);

    assertEquals(singletonList("success:alice"), tracker.events);
  }

  @Test
  void emptySubmittedLoginIsCountedAsMissing() {
    Authentication submitted = new UsernamePasswordAuthenticationToken("", "pw");

    DECORATE.onLogin(submitted, new BadCredentialsException("bad"), null);

    assertEquals(emptyList(), tracker.events);
    assertEquals(
        singletonList("framework:spring_security,event_type:login_failure x1"),
        missingUserLoginMetrics());
  }

  private static List<String> missingUserLoginMetrics() {
    WafMetricCollector collector = WafMetricCollector.get();
    collector.prepareMetrics();
    List<String> metrics = new ArrayList<>();
    for (WafMetricCollector.WafMetric metric : collector.drain()) {
      if (metric.metricName.equals("instrum.user_auth.missing_user_login")) {
        metrics.add(String.join(",", metric.tags) + " x" + metric.value);
      }
    }
    return metrics;
  }

  /** Records login events instead of writing them to a trace. */
  private static class RecordingTracker extends AppSecEventTracker {
    final List<String> events = new ArrayList<>();

    @Override
    public void onLoginSuccessEvent(
        UserIdCollectionMode mode, String login, Map<String, String> metadata) {
      events.add("success:" + login);
    }

    @Override
    public void onLoginFailureEvent(
        UserIdCollectionMode mode, String login, Boolean exists, Map<String, String> metadata) {
      events.add("failure:" + login);
    }
  }

  /** A principal whose username is null, e.g. a user entity keyed by email or id. */
  private static class NamelessUser implements UserDetails {
    @Override
    public Collection<? extends GrantedAuthority> getAuthorities() {
      return AuthorityUtils.NO_AUTHORITIES;
    }

    @Override
    public String getPassword() {
      return null;
    }

    @Override
    public String getUsername() {
      return null;
    }

    @Override
    public boolean isAccountNonExpired() {
      return true;
    }

    @Override
    public boolean isAccountNonLocked() {
      return true;
    }

    @Override
    public boolean isCredentialsNonExpired() {
      return true;
    }

    @Override
    public boolean isEnabled() {
      return true;
    }
  }
}
