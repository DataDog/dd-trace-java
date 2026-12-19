package datadog.remoteconfig;

import run.endive.log.Logger;
import run.endive.log.Logger.Level;

/**
 * Discards all Endive/WASI log output.
 *
 * <p>The Endive default logger routes through {@code java.lang.System.getLogger}, which falls back
 * to {@code java.util.logging} and initializes the application's {@code java.util.logging.manager}
 * on whichever thread logs first. When the WASM remote-config poller starts during premain, that
 * would configure the application's log manager from an agent thread before the application can,
 * leaving it unconfigured. Routing the reactor to this silent logger keeps the agent off the
 * application's logging system entirely; the poller reports its own warnings through its SLF4J
 * logger.
 */
enum SilentEndiveLogger implements Logger {
  INSTANCE;

  @Override
  public void log(Level level, String message, Throwable thrown) {}

  @Override
  public boolean isLoggable(Level level) {
    return false;
  }
}
