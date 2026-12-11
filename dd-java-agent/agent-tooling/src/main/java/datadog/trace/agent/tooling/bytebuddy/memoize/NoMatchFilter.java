package datadog.trace.agent.tooling.bytebuddy.memoize;

import static datadog.trace.util.AgentThreadFactory.AGENT_THREAD_GROUP;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.WRITE;

import datadog.instrument.utils.ClassNameFilter;
import datadog.trace.api.Config;
import datadog.trace.api.DDTraceApiInfo;
import datadog.trace.api.InstrumenterConfig;
import datadog.trace.api.internal.VisibleForTesting;
import datadog.trace.util.AgentTaskScheduler;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Builds a persistable compact filter that records uninteresting types. */
final class NoMatchFilter {
  private static final Logger log = LoggerFactory.getLogger(NoMatchFilter.class);

  private static final String TRACER_VERSION_HEADER = "dd-java-agent";
  private static final String NO_MATCH_FILTER_HEADER = "NoMatchFilter";

  /** Filter being collected by this run that still needs persisting; null when not collecting. */
  private static volatile Persister pendingPersister;

  private NoMatchFilter() {}

  public static ClassNameFilter build() {
    Path noMatchFile = discoverNoMatchFile();
    if (null != noMatchFile) {
      // support persisting/restoring no-match results
      try {
        if (Files.exists(noMatchFile)) {
          // restore existing filter with previously collected results
          return seedNoMatchFilter(noMatchFile);
        } else {
          // populate filter from current run and persist after install and at shutdown
          ClassNameFilter filter = emptyNoMatchFilter();
          Persister persister = new Persister(noMatchFile, filter);
          Runtime.getRuntime()
              .addShutdownHook(
                  new Thread(AGENT_THREAD_GROUP, persister, "dd-NoMatchFilter-persist-hook"));
          pendingPersister = persister;
          return filter;
        }
      } catch (Throwable e) {
        log.debug("Unable to use NoMatchFilter at {}", noMatchFile, e);
      }
    }
    return emptyNoMatchFilter();
  }

  /**
   * Persists a snapshot of the filter once the agent has finished matching already loaded types.
   *
   * <p>Applications restored from an AOT cache load most of their classes before the agent starts,
   * so this snapshot already covers most of the matching work. Writing it now means the filter is
   * kept even when the JVM exits without running shutdown hooks, such as {@code Runtime.halt} from
   * {@code -Dspring.context.exit=onRefresh}. The shutdown hook still persists the complete filter.
   */
  static void persistAfterInstall() {
    Persister persister = pendingPersister;
    if (null != persister) {
      // write from an agent thread to keep file I/O off the premain thread
      AgentTaskScheduler.get().execute(persister);
    }
  }

  private static Path discoverNoMatchFile() {
    String cacheDir = InstrumenterConfig.get().getResolverCacheDir();
    if (null == cacheDir) {
      return null;
    }

    // use different file for each tracer + service combination
    String filterKey =
        DDTraceApiInfo.VERSION
            + "/"
            + Config.get().getServiceName()
            + "/"
            + Config.get().getVersion();

    String noMatchFilterName =
        UUID.nameUUIDFromBytes(filterKey.getBytes(StandardCharsets.UTF_8)) + "-nomatch.filter";

    return Paths.get(cacheDir, noMatchFilterName);
  }

  private static ClassNameFilter emptyNoMatchFilter() {
    return new ClassNameFilter(InstrumenterConfig.get().getResolverNoMatchesSize());
  }

  @VisibleForTesting
  static ClassNameFilter seedNoMatchFilter(Path noMatchFile) {
    log.debug("Seeding NoMatchFilter from {}", noMatchFile);
    try (DataInputStream in =
        new DataInputStream(new BufferedInputStream(Files.newInputStream(noMatchFile)))) {
      while (true) {
        switch (in.readUTF()) {
          case TRACER_VERSION_HEADER:
            expectVersion(in, DDTraceApiInfo.VERSION);
            break;
          case NO_MATCH_FILTER_HEADER:
            return ClassNameFilter.readFrom(in);
          default:
            throw new IOException("unexpected content");
        }
      }
    } catch (Throwable e) {
      if (log.isDebugEnabled()) {
        log.info("Unable to seed NoMatchFilter from {}", noMatchFile, e);
      } else {
        log.info("Unable to seed NoMatchFilter from {}: {}", noMatchFile, e.getMessage());
      }
      return emptyNoMatchFilter();
    }
  }

  private static void expectVersion(DataInputStream in, String version) throws IOException {
    if (!version.equals(in.readUTF())) {
      throw new IOException("version mismatch");
    }
  }

  static void persistNoMatchFilter(Path noMatchFile, ClassNameFilter filter) {
    log.debug("Persisting NoMatchFilter to {}", noMatchFile);
    Path tempFile = null;
    try {
      // write to a temporary file first, so readers never see a partially written filter;
      // not Files.createTempFile, which ignores the umask and would make the filter owner-only
      tempFile =
          noMatchFile.resolveSibling(
              noMatchFile.getFileName()
                  + "."
                  + Long.toHexString(ThreadLocalRandom.current().nextLong())
                  + ".tmp");
      try (DataOutputStream out =
          new DataOutputStream(
              new BufferedOutputStream(Files.newOutputStream(tempFile, CREATE_NEW, WRITE)))) {
        out.writeUTF(TRACER_VERSION_HEADER);
        out.writeUTF(DDTraceApiInfo.VERSION);
        out.writeUTF(NO_MATCH_FILTER_HEADER);
        filter.writeTo(out);
      }
      try {
        Files.move(tempFile, noMatchFile, ATOMIC_MOVE);
      } catch (AtomicMoveNotSupportedException e) {
        Files.move(tempFile, noMatchFile, REPLACE_EXISTING);
      }
      tempFile = null;
    } catch (IOException e) {
      if (log.isDebugEnabled()) {
        log.info("Unable to persist NoMatchFilter to {}", noMatchFile, e);
      } else {
        log.info("Unable to persist NoMatchFilter to {}: {}", noMatchFile, e.getMessage());
      }
    } finally {
      if (null != tempFile) {
        try {
          Files.deleteIfExists(tempFile);
        } catch (IOException ignore) {
        }
      }
    }
  }

  /** Persists the filter collected by this run; writes are serialized. */
  private static final class Persister implements Runnable {
    private final Path noMatchFile;
    private final ClassNameFilter filter;

    Persister(Path noMatchFile, ClassNameFilter filter) {
      this.noMatchFile = noMatchFile;
      this.filter = filter;
    }

    @Override
    public synchronized void run() {
      persistNoMatchFilter(noMatchFile, filter);
    }
  }
}
