package datadog.communication.ddagent;

import static datadog.trace.util.AgentThreadFactory.AgentThread.AGENT_SHUTDOWN;
import static datadog.trace.util.AgentThreadFactory.newAgentThread;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs the agent shutdown steps in one JVM hook. Separate JVM hooks can run concurrently. Producers
 * publish their last metrics before telemetry drains them. Transports stay open until that drain
 * finishes or times out.
 */
public final class AgentShutdown implements Runnable {
  private static final Logger log = LoggerFactory.getLogger(AgentShutdown.class);

  public enum Phase {
    PRODUCERS,
    TELEMETRY,
    RESOURCES
  }

  private final EnumMap<Phase, List<Runnable>> actions = new EnumMap<>(Phase.class);
  private boolean hookRegistered;
  private boolean started;

  AgentShutdown() {
    for (Phase phase : Phase.values()) {
      actions.put(phase, new ArrayList<>());
    }
  }

  /** Only create a hook when a component needs it. Callers hold this object's monitor. */
  private List<Runnable> pending(Phase phase) {
    if (!hookRegistered && !started) {
      try {
        Runtime.getRuntime().addShutdownHook(newAgentThread(AGENT_SHUTDOWN, this));
        hookRegistered = true;
      } catch (IllegalStateException e) {
        // The JVM started shutdown before the first registration.
        started = true;
        actions.clear();
      } catch (SecurityException e) {
        log.warn("Cannot register the agent shutdown hook", e);
      }
    }
    return actions.get(phase);
  }

  /**
   * Start a worker and register its stop action together so shutdown cannot miss a running worker.
   * If shutdown already reached this phase, leave the worker unstarted.
   */
  public synchronized void startWorker(Phase phase, Thread worker, Runnable stop) {
    List<Runnable> steps = pending(phase);
    if (steps != null) {
      worker.start();
      steps.add(stop);
    }
  }

  /** Register work until its phase starts. After that, close late components immediately. */
  public void register(Phase phase, Runnable action) {
    synchronized (this) {
      List<Runnable> steps = pending(phase);
      if (steps != null) {
        steps.add(action);
        return;
      }
    }
    runAction(phase, action);
  }

  @Override
  public void run() {
    synchronized (this) {
      if (started) {
        return;
      }
      started = true;
    }
    for (Phase phase : Phase.values()) {
      List<Runnable> steps;
      synchronized (this) {
        steps = actions.remove(phase);
      }
      for (Runnable step : steps) {
        runAction(phase, step);
      }
    }
  }

  private static void runAction(Phase phase, Runnable action) {
    try {
      action.run();
    } catch (Throwable failure) {
      log.error("Agent shutdown failed in phase {}", phase, failure);
    }
  }
}
