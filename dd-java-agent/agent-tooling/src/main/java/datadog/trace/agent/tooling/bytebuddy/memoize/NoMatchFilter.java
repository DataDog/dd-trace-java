package datadog.trace.agent.tooling.bytebuddy.memoize;

import static datadog.trace.util.AgentThreadFactory.AGENT_THREAD_GROUP;

import datadog.instrument.utils.ClassNameFilter;
import datadog.trace.api.Config;
import datadog.trace.api.DDTraceApiInfo;
import datadog.trace.api.InstrumenterConfig;
import datadog.trace.api.internal.VisibleForTesting;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Builds a persistable compact filter that records uninteresting types.
 *
 * <p>Only uses {@code java.io} for file access, because this runs during premain where {@code
 * java.nio.file} must be avoided (see docs/bootstrap_design_guidelines.md).
 */
final class NoMatchFilter {
  private static final Logger log = LoggerFactory.getLogger(NoMatchFilter.class);

  private static final String TRACER_VERSION_HEADER = "dd-java-agent";
  private static final String NO_MATCH_FILTER_HEADER = "NoMatchFilter";

  /** Filter being collected by this run that still needs persisting; null when not collecting. */
  private static volatile Persister pendingPersister;

  private NoMatchFilter() {}

  public static ClassNameFilter build() {
    File noMatchFile = discoverNoMatchFile();
    if (null != noMatchFile) {
      // support persisting/restoring no-match results
      try {
        if (noMatchFile.exists()) {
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
   * so this snapshot already covers most of the matching work. It is written synchronously, so the
   * filter is kept even when the JVM halts right after startup without running shutdown hooks, such
   * as {@code Runtime.halt} from {@code -Dspring.context.exit=onRefresh}. The snapshot never
   * replaces a filter that another JVM has already published; the shutdown hook still persists the
   * complete filter.
   */
  static void persistAfterInstall() {
    Persister persister = pendingPersister;
    if (null != persister) {
      persister.persist(false);
    }
  }

  private static File discoverNoMatchFile() {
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

    return new File(cacheDir, noMatchFilterName);
  }

  private static ClassNameFilter emptyNoMatchFilter() {
    return new ClassNameFilter(InstrumenterConfig.get().getResolverNoMatchesSize());
  }

  @VisibleForTesting
  static ClassNameFilter seedNoMatchFilter(File noMatchFile) {
    log.debug("Seeding NoMatchFilter from {}", noMatchFile);
    try (DataInputStream in =
        new DataInputStream(new BufferedInputStream(new FileInputStream(noMatchFile)))) {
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

  /**
   * Writes the filter to a temporary file, then renames it into place so readers never see a
   * partially written filter. The temporary file is created with {@code java.io}, so its
   * permissions follow the umask and the filter stays readable by applications running as another
   * user.
   *
   * @param replaceExisting whether to replace a filter file that already exists
   */
  @VisibleForTesting
  static void persistNoMatchFilter(
      File noMatchFile, ClassNameFilter filter, boolean replaceExisting) {
    log.debug("Persisting NoMatchFilter to {}", noMatchFile);
    File tempFile =
        new File(
            noMatchFile.getAbsoluteFile().getParentFile(),
            noMatchFile.getName()
                + "."
                + Long.toHexString(ThreadLocalRandom.current().nextLong())
                + ".tmp");
    try {
      try (DataOutputStream out =
          new DataOutputStream(new BufferedOutputStream(new FileOutputStream(tempFile)))) {
        out.writeUTF(TRACER_VERSION_HEADER);
        out.writeUTF(DDTraceApiInfo.VERSION);
        out.writeUTF(NO_MATCH_FILTER_HEADER);
        filter.writeTo(out);
      }
      publish(tempFile, noMatchFile, replaceExisting);
    } catch (IOException e) {
      if (log.isDebugEnabled()) {
        log.info("Unable to persist NoMatchFilter to {}", noMatchFile, e);
      } else {
        log.info("Unable to persist NoMatchFilter to {}: {}", noMatchFile, e.getMessage());
      }
    } finally {
      if (tempFile.exists() && !tempFile.delete()) {
        log.debug("Unable to delete {}", tempFile);
      }
    }
  }

  private static void publish(File tempFile, File noMatchFile, boolean replaceExisting)
      throws IOException {
    if (!replaceExisting && noMatchFile.exists()) {
      // another JVM sharing the cache directory got there first, keep its (fuller) filter
      return;
    }
    // atomically replaces any existing file on POSIX systems
    if (tempFile.renameTo(noMatchFile)) {
      return;
    }
    // some platforms such as Windows refuse to rename over an existing file
    if (replaceExisting && noMatchFile.delete() && tempFile.renameTo(noMatchFile)) {
      return;
    }
    throw new IOException("unable to rename " + tempFile + " to " + noMatchFile);
  }

  /** Persists the filter collected by this run; writes are serialized. */
  private static final class Persister implements Runnable {
    private final File noMatchFile;
    private final ClassNameFilter filter;

    Persister(File noMatchFile, ClassNameFilter filter) {
      this.noMatchFile = noMatchFile;
      this.filter = filter;
    }

    synchronized void persist(boolean replaceExisting) {
      persistNoMatchFilter(noMatchFile, filter, replaceExisting);
    }

    /** Shutdown hook: persists the complete filter. */
    @Override
    public void run() {
      persist(true);
    }
  }
}
