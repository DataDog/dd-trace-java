package datadog.trace.bootstrap.jit;

import static java.util.Collections.emptyMap;
import static java.util.Collections.emptySet;
import static java.util.Collections.singleton;
import static java.util.Collections.singletonMap;

import java.lang.instrument.Instrumentation;
import java.util.function.Consumer;

/**
 * Opens {@code java.util} to the module holding {@link StreamFusion} on Java 9+, so it can read the
 * collection inside an unmodifiable wrapper and fuse pipelines over wrappers of trusted
 * collections. Loaded by name only on 9+, and called through {@link Consumer} so callers compiled
 * for Java 8 need no reflection beyond loading the class.
 */
public final class StreamFusionModuleAccess implements Consumer<Instrumentation> {
  @Override
  public void accept(Instrumentation inst) {
    Module javaBase = Object.class.getModule();
    inst.redefineModule(
        javaBase,
        emptySet(),
        emptyMap(),
        singletonMap("java.util", singleton(StreamFusion.class.getModule())),
        emptySet(),
        emptyMap());
  }
}
