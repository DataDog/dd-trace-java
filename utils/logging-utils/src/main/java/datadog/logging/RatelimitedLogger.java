package datadog.logging;

import datadog.trace.api.internal.VisibleForTesting;
import datadog.trace.api.time.SystemTimeSource;
import datadog.trace.api.time.TimeSource;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.Marker;

/**
 * Logger that logs message once per given delay if debugging is disabled. If debugging is enabled
 * then it logs every time.
 */
public class RatelimitedLogger {
  private final Logger log;
  private final long delayNanos;
  private final String noLogMessage;
  private final TimeSource timeSource;
  private final AtomicLong nextLogNanos;

  public RatelimitedLogger(final Logger log, final int delay, final TimeUnit timeUnit) {
    this(log, delay, timeUnit, SystemTimeSource.INSTANCE);
  }

  @VisibleForTesting
  RatelimitedLogger(
      final Logger log,
      final int delay,
      final TimeUnit timeUnit,
      final TimeSource timeSource
  ) {
    this.log = log;
    this.delayNanos = timeUnit.toNanos(delay);
    this.noLogMessage = createNoLogMessage(" (Will not log warnings for ", ")", delay, timeUnit);
    this.timeSource = timeSource;
    nextLogNanos = new AtomicLong(timeSource.getNanoTicks());
  }

  /**
   * @return true if actually logged the message, false otherwise
   */
  public boolean warn(final String format, final Object... arguments) {
    return warn(null, format, arguments);
  }

  public boolean warn(Marker marker, final String format, final Object... arguments) {
    if (log.isDebugEnabled()) {
      log.warn(marker, format, arguments);
      return true;
    }
    if (acquire()) {
      log.warn(marker, format + noLogMessage, arguments);
      return true;
    }
    return false;
  }

  /**
   * As {@link #warn(String, Object...)} with one {@code int} argument, which is boxed only when the
   * message is logged: a caller on a hot path that is usually rate-limited allocates nothing.
   *
   * @return true if actually logged the message, false otherwise
   */
  public boolean warn(final String format, final int argument) {
    if (log.isDebugEnabled()) {
      log.warn((Marker) null, format, new Object[] {argument});
      return true;
    }
    if (acquire()) {
      log.warn((Marker) null, format + noLogMessage, new Object[] {argument});
      return true;
    }
    return false;
  }

  /**
   * Whether a rate-limited warning may be logged now; if so, starts the next delay.
   */
  private boolean acquire() {
    if (!log.isWarnEnabled()) {
      return false;
    }
    final long next = nextLogNanos.get();
    final long now = timeSource.getNanoTicks();
    return now - next >= 0 && nextLogNanos.compareAndSet(next, now + delayNanos);
  }

  private static String createNoLogMessage(
      String prefix,
      String postfix,
      int delay,
      TimeUnit timeUnit
  ) {
    StringBuilder noLogStringBuilder = new StringBuilder(prefix);
    noLogStringBuilder.append(delay);
    noLogStringBuilder.append(' ');
    String unit = timeUnit.name().toLowerCase(Locale.ROOT);
    // should we drop the plural s or not?
    unit = delay == 1 ? unit.substring(0, unit.length() - 1) : unit;
    noLogStringBuilder.append(unit);
    noLogStringBuilder.append(postfix);
    return noLogStringBuilder.toString();
  }
}
