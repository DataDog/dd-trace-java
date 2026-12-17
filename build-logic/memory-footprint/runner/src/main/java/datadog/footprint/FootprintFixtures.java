package datadog.footprint;

/** Bridges opt-in Gradle fixture jars without adding the module test harness to the probe. */
final class FootprintFixtures {
  private static final String PACKAGE = "datadog.footprint.fixtures.";
  private static final String[] CLASSES = {
    "SpringMvcFootprint", "ExecutorFootprint", "KafkaFootprint", "SqsFootprint"
  };
  private static final boolean PRESENT = detect();

  static boolean present() {
    return PRESENT;
  }

  private static boolean detect() {
    ClassLoader loader = FootprintFixtures.class.getClassLoader();
    int found = 0;
    for (String name : CLASSES) {
      if (loader.getResource((PACKAGE + name).replace('.', '/') + ".class") != null) {
        found++;
      }
    }
    if (found != 0 && found != CLASSES.length) {
      throw new IllegalStateException("Expected all four module footprint fixture jars");
    }
    return found == CLASSES.length;
  }

  @SuppressWarnings("unchecked")
  static <T> T create(String name, String method, Class<?>[] parameters, Object... args) {
    try {
      return (T) Class.forName(PACKAGE + name).getMethod(method, parameters).invoke(null, args);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException("Cannot create footprint fixture " + name, e);
    }
  }
}
