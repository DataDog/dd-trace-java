package datadog.trace.instrumentation.maven3;

import static java.util.Collections.addAll;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import javax.annotation.Nullable;
import org.apache.maven.AbstractMavenLifecycleParticipant;
import org.apache.maven.artifact.versioning.ComparableVersion;
import org.apache.maven.cli.MavenCli;
import org.apache.maven.eventspy.AbstractEventSpy;
import org.apache.maven.eventspy.EventSpy;
import org.apache.maven.execution.ExecutionEvent;
import org.apache.maven.execution.MavenExecutionResult;
import org.apache.maven.execution.MavenSession;
import org.codehaus.plexus.PlexusContainer;
import org.eclipse.aether.transfer.ArtifactTransferException;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

public abstract class AbstractMavenTest {
  private static final Logger LOGGER = LoggerFactory.getLogger(AbstractMavenTest.class);
  private static final int MAVEN_BUILD_ATTEMPTS = 3;
  private static final long MAVEN_BUILD_RETRY_DELAY_MILLIS = 5_000;

  @TempDir static Path WORKING_DIRECTORY;

  protected AbstractMavenTest() {
    System.setProperty(
        "maven.multiModuleProjectDirectory", WORKING_DIRECTORY.toAbsolutePath().toString());
  }

  protected static ComparableVersion getCurrentMavenVersion() {
    return new ComparableVersion(MavenSession.class.getPackage().getImplementationVersion());
  }

  protected static String getLatestMavenSurefireVersion() {
    // The pinned value is bumped on a schedule by the update-smoke-test-latest-versions workflow.
    // See latest-tool-versions.properties.
    String version = loadLatestToolVersions().getProperty("maven-surefire.latest");
    LOGGER.info("Will run the 'latest' tests with Maven Surefire version {}", version);
    return version;
  }

  private static Properties loadLatestToolVersions() {
    Properties properties = new Properties();
    try (InputStream stream =
        AbstractMavenTest.class
            .getClassLoader()
            .getResourceAsStream("latest-tool-versions.properties")) {
      if (stream == null) {
        throw new IllegalStateException(
            "Could not find latest-tool-versions.properties on classpath");
      }
      properties.load(stream);
    } catch (IOException e) {
      throw new RuntimeException(e);
    }
    return properties;
  }

  protected void executeMaven(
      Function<ExecutionEvent, Boolean> mojoStartedHandler,
      String pomPath,
      String goal,
      String... additionalArgs)
      throws Exception {
    executeMaven(mojoStartedHandler, pomPath, goal, null, null, additionalArgs);
  }

  protected void executeMaven(
      Function<ExecutionEvent, Boolean> mojoStartedHandler,
      String pomPath,
      String goal,
      PrintStream stdOut,
      PrintStream stderr,
      String... additionalArgs)
      throws Exception {
    File pomFile = new File(AbstractMavenTest.class.getResource(pomPath).toURI());
    executeMaven(mojoStartedHandler, null, pomFile, goal, stdOut, stderr, additionalArgs);
  }

  protected void executeMaven(
      Function<ExecutionEvent, Boolean> mojoStartedHandler,
      @Nullable AbstractMavenLifecycleParticipant lifecycleParticipant,
      File pomFile,
      String goal,
      PrintStream stdOut,
      PrintStream stderr,
      String... additionalArgs)
      throws Exception {
    List<String> arguments = new ArrayList<>();
    addAll(arguments, "-f", pomFile.getAbsolutePath(), goal);
    // Cap Aether's HTTP read timeout so a stalled Maven Central fetch fails fast.
    // Default is 30 min, which exceeds the 20-min Gradle test task timeout and turns
    // a network stall into an opaque "Timeout has been exceeded" task abort.
    arguments.add("-Daether.connector.requestTimeout=60000");
    if (System.getenv("MAVEN_REPOSITORY_PROXY") != null) {
      File settingsFile =
          new File(AbstractMavenTest.class.getResource("/settings.mirror.xml").toURI());
      addAll(arguments, "-s", settingsFile.getAbsolutePath());
    }
    addAll(arguments, additionalArgs);

    MojoStartedSpy spy =
        runMaven(mojoStartedHandler, lifecycleParticipant, arguments, stdOut, stderr);
    for (int attempt = 1; attempt < MAVEN_BUILD_ATTEMPTS && spy.artifactTransferFailed; attempt++) {
      Thread.sleep(MAVEN_BUILD_RETRY_DELAY_MILLIS);
      spy = runMaven(mojoStartedHandler, lifecycleParticipant, arguments, stdOut, stderr);
    }

    Throwable error = spy.handlerError.get();
    if (error instanceof Exception) {
      throw (Exception) error;
    } else if (error instanceof Error) {
      throw (Error) error;
    } else if (error != null) {
      throw new RuntimeException(error);
    }
    assertTrue(spy.handlerRan.get());
  }

  private static MojoStartedSpy runMaven(
      Function<ExecutionEvent, Boolean> mojoStartedHandler,
      @Nullable AbstractMavenLifecycleParticipant lifecycleParticipant,
      List<String> arguments,
      PrintStream stdOut,
      PrintStream stderr) {
    // Workaround for maven-surefire 3.5.5+ bug (https://github.com/apache/maven-surefire/pull/3241)
    // when Logback's MDC is uninitialized on the thread calling MavenCli.
    MDC.put("_init", "true");
    MDC.remove("_init");
    MojoStartedSpy spy = new MojoStartedSpy(mojoStartedHandler);
    MavenCli mavenCli =
        new MavenCli() {
          @Override
          protected void customizeContainer(PlexusContainer container) {
            container.addComponent(spy, EventSpy.class, null);
            if (lifecycleParticipant != null) {
              container.addComponent(
                  lifecycleParticipant,
                  AbstractMavenLifecycleParticipant.class,
                  "test-lifecycle-participant");
            }
          }
        };
    mavenCli.doMain(
        arguments.toArray(new String[0]),
        WORKING_DIRECTORY.toAbsolutePath().toString(),
        stdOut,
        stderr);
    return spy;
  }

  private static boolean hasArtifactTransferFailure(MavenExecutionResult result) {
    for (Throwable exception : result.getExceptions()) {
      for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
        if (cause instanceof ArtifactTransferException) {
          return true;
        }
      }
    }
    return false;
  }

  private static final class MojoStartedSpy extends AbstractEventSpy {
    private final Function<ExecutionEvent, Boolean> mojoStartedHandler;
    private final AtomicBoolean handlerRan = new AtomicBoolean(false);
    private final AtomicReference<Throwable> handlerError = new AtomicReference<>(null);
    private boolean artifactTransferFailed;

    private MojoStartedSpy(Function<ExecutionEvent, Boolean> mojoStartedHandler) {
      this.mojoStartedHandler = mojoStartedHandler;
    }

    @Override
    public void onEvent(Object o) {
      if (o instanceof MavenExecutionResult) {
        artifactTransferFailed = hasArtifactTransferFailure((MavenExecutionResult) o);
        return;
      }
      if (!(o instanceof ExecutionEvent)) {
        return;
      }
      ExecutionEvent executionEvent = (ExecutionEvent) o;
      if (executionEvent.getType() != ExecutionEvent.Type.MojoStarted) {
        return;
      }
      try {
        handlerRan.compareAndSet(false, mojoStartedHandler.apply(executionEvent));
      } catch (Throwable error) {
        handlerError.compareAndSet(null, error);
      }
    }
  }
}
