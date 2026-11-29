package datadog.trace.civisibility.coverage.probe;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.function.BiFunction;
import java.util.function.Function;

/** Defines classes of the given packages, instrumented by probes or by the given instrumenter. */
final class FixtureLoader extends ClassLoader {
  /** Inserts probes with the class file patcher, as the tracer does. */
  static final BiFunction<byte[], ClassLoader, byte[]> PATCHER =
      (bytes, loader) -> ProbeClassTransformer.instrument(bytes, loader, true);

  /** Inserts probes with ASM, as the tracer does in classes the class file patcher leaves to it. */
  static final BiFunction<byte[], ClassLoader, byte[]> ASM =
      (bytes, loader) ->
          ProbeClassTransformer.register(
              ProbeClassTransformer.instrumentWithAsm(bytes, true, -1), loader);

  private final Function<byte[], byte[]> instrumenter;
  private final BiFunction<byte[], ClassLoader, byte[]> probes;
  private final String[] packages;

  FixtureLoader(Function<byte[], byte[]> instrumenter, String... packages) {
    this(instrumenter, instrumenter == null ? PATCHER : null, packages);
  }

  /**
   * With both an instrumenter and {@code probes}, the probes instrument what the instrumenter
   * returns, as when another agent transforms a class before the tracer does.
   */
  FixtureLoader(
      Function<byte[], byte[]> instrumenter,
      BiFunction<byte[], ClassLoader, byte[]> probes,
      String... packages) {
    super(FixtureLoader.class.getClassLoader());
    this.instrumenter = instrumenter;
    this.probes = probes;
    this.packages = packages;
  }

  private boolean isInstrumented(String name) {
    for (String prefix : packages) {
      if (name.startsWith(prefix)) {
        return true;
      }
    }
    return false;
  }

  @Override
  protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
    if (!isInstrumented(name)) {
      return super.loadClass(name, resolve);
    }
    synchronized (getClassLoadingLock(name)) {
      Class<?> loaded = findLoadedClass(name);
      if (loaded != null) {
        return loaded;
      }
      byte[] bytes = read(name);
      if (instrumenter != null) {
        byte[] instrumented = instrumenter.apply(bytes);
        bytes = instrumented != null ? instrumented : bytes;
      }
      if (probes != null) {
        byte[] probed = probes.apply(bytes, this);
        bytes = probed != null ? probed : bytes;
      }
      return defineClass(name, bytes, 0, bytes.length);
    }
  }

  private byte[] read(String name) throws ClassNotFoundException {
    try (InputStream in = getParent().getResourceAsStream(name.replace('.', '/') + ".class")) {
      if (in == null) {
        throw new ClassNotFoundException(name);
      }
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buffer = new byte[8192];
      for (int read; (read = in.read(buffer)) != -1; ) {
        out.write(buffer, 0, read);
      }
      return out.toByteArray();
    } catch (IOException e) {
      throw new ClassNotFoundException(name, e);
    }
  }
}
