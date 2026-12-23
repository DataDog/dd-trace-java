package datadog.trace.agent.tooling;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.agent.tooling.bytebuddy.SharedTypePools;
import datadog.trace.agent.tooling.bytebuddy.matcher.DDElementMatchers;
import datadog.trace.instrumentation.pekkohttp.PekkoHttpAsyncSuppressionInstrumentation;
import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.BitSet;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.dynamic.DynamicType;
import net.bytebuddy.pool.TypePool;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PekkoHttpAsyncSuppressionMatcherTest {
  private static final String GRAPH_STAGE_LOGIC = "org.apache.pekko.stream.stage.GraphStageLogic";
  private static final String STAGE = "org.apache.pekko.http.impl.util.StreamUtils$ProbeStage";

  @BeforeAll
  static void registerMatchers() {
    DDElementMatchers.registerAsSupplier();
    SharedTypePools.registerIfAbsent(SharedTypePools.simpleCache());
  }

  @ParameterizedTest(name = "library available before first probe: {0}")
  @ValueSource(booleans = {false, true})
  void matchesStageWhenLibraryBecomesAvailable(boolean availableAtFirstProbe, @TempDir File library)
      throws Exception {
    DynamicType.Unloaded<?> logic =
        new ByteBuddy().subclass(Object.class).name(GRAPH_STAGE_LOGIC).make();
    logic.saveIn(library);
    new ByteBuddy().subclass(logic.getTypeDescription()).name(STAGE).make().saveIn(library);

    PekkoHttpAsyncSuppressionInstrumentation instrumentation =
        new PekkoHttpAsyncSuppressionInstrumentation();
    MatchRecorder recorder = new MatchRecorder.ForHierarchy(0, instrumentation);

    try (MutablePekkoLoader loader = new MutablePekkoLoader()) {
      String resource = GRAPH_STAGE_LOGIC.replace('.', '/') + ".class";
      assertNull(loader.getResource(resource));
      if (availableAtFirstProbe) {
        loader.addURL(library.toURI().toURL());
      }
      BitSet matches = new BitSet();
      recorder.record(TypeDescription.ForLoadedType.of(Object.class), loader, null, matches);
      assertFalse(matches.get(0));

      if (!availableAtFirstProbe) {
        loader.addURL(library.toURI().toURL());
      }
      assertNotNull(loader.getResource(resource));
      TypeDescription stage = TypePool.Default.of(loader).describe(STAGE).resolve();
      assertTrue(instrumentation.hierarchyMatcher().matches(stage));
      recorder.record(stage, loader, null, matches);
      assertTrue(matches.get(0), "Suppression must still match after an earlier loader probe");
    }
  }

  private static final class MutablePekkoLoader extends URLClassLoader {
    MutablePekkoLoader() {
      super(new URL[0], PekkoHttpAsyncSuppressionMatcherTest.class.getClassLoader());
    }

    @Override
    public void addURL(URL url) {
      super.addURL(url);
    }

    @Override
    public URL getResource(String name) {
      // Keep Pekko isolated even when another test suite adds it to the parent classpath.
      return name.startsWith("org/apache/pekko/") ? findResource(name) : super.getResource(name);
    }
  }
}
