package datadog.trace.agent.tooling.bytebuddy.memoize;

import static datadog.trace.util.AgentThreadFactory.AGENT_THREAD_GROUP;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Builds a persistable compact filter that records uninteresting types.
 *
 * <p>Uses {@code java.io} for file access that can happen during premain, where {@code
 * java.nio.file} must be avoided (see docs/bootstrap_design_guidelines.md). Only the shutdown hook
 * uses {@code java.nio.file}, through {@link ShutdownPublisher}.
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

    return resolveNoMatchFile(cacheDir, noMatchFilterName);
  }

  /**
   * Resolves the filter file against the absolute cache directory, so reads, writes and temporary
   * files all agree on it. An empty directory setting means the working directory.
   */
  @VisibleForTesting
  static File resolveNoMatchFile(String cacheDir, String noMatchFilterName) {
    try {
      return new File(new File(cacheDir).getAbsoluteFile(), noMatchFilterName);
    } catch (SecurityException e) {
      log.debug("Unable to resolve NoMatchFilter directory {}", cacheDir, e);
      return null;
    }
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
            noMatchFile.getParentFile(),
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
    if (replaceExisting) {
      ShutdownPublisher.replace(tempFile, noMatchFile);
      return;
    }
    if (noMatchFile.exists()) {
      // another JVM sharing the cache directory got there first, keep its (fuller) filter
      return;
    }
    // java.io has no rename that atomically fails when the target exists on POSIX, so another JVM
    // could publish its complete filter just after the check above; we would then replace it with
    // this snapshot, which is less complete but still correct, and our shutdown hook replaces it
    // again with our complete filter
    if (!tempFile.renameTo(noMatchFile) && !noMatchFile.exists()) {
      throw new IOException("unable to rename " + tempFile + " to " + noMatchFile);
    }
  }

  /**
   * Replaces the published filter at shutdown, when {@code java.nio.file} is safe to use. Kept in
   * its own class so {@code java.nio.file} is only loaded if the shutdown hook runs.
   */
  private static final class ShutdownPublisher {
    static void replace(File tempFile, File noMatchFile) throws IOException {
      Path source = tempFile.toPath();
      Path target = noMatchFile.toPath();
      try {
        // atomically replaces any existing filter, so readers never find the file missing
        Files.move(source, target, ATOMIC_MOVE);
      } catch (IOException e) {
        // atomic moves are optional, and some providers refuse them when the target exists
        Files.move(source, target, REPLACE_EXISTING);
      }
    }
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
      try {
        persistNoMatchFilter(noMatchFile, filter, replaceExisting);
      } catch (Throwable e) {
        // persisting is optional, e.g. a security policy may deny writing to the cache directory
        log.debug("Unable to persist NoMatchFilter to {}", noMatchFile, e);
      }
    }

    /** Shutdown hook: persists the complete filter. */
    @Override
    public void run() {
      persist(true);
    }
  }
}
