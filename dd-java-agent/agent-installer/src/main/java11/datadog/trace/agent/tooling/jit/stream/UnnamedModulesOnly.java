package datadog.trace.agent.tooling.jit.stream;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.IllegalClassFormatException;
import java.security.ProtectionDomain;
import java.util.function.UnaryOperator;

/**
 * Restricts a transformer to classes in unnamed modules (Java 9+).
 *
 * <p>Rewritten classes call {@code datadog.trace.bootstrap.jit.StreamFusion}, which is in the
 * bootstrap loader's unnamed module. A named module does not read that module, so those calls would
 * fail with {@code IllegalAccessError}. Classes in named modules are left unchanged.
 *
 * <p>Loaded by name only on Java 9+, then used through {@link UnaryOperator}.
 */
public final class UnnamedModulesOnly implements UnaryOperator<ClassFileTransformer> {
  @Override
  public ClassFileTransformer apply(ClassFileTransformer delegate) {
    return new Filter(delegate);
  }

  private static final class Filter implements ClassFileTransformer {
    private final ClassFileTransformer delegate;

    Filter(ClassFileTransformer delegate) {
      this.delegate = delegate;
    }

    @Override
    public byte[] transform(
        Module module,
        ClassLoader loader,
        String name,
        Class<?> classBeingRedefined,
        ProtectionDomain protectionDomain,
        byte[] bytes)
        throws IllegalClassFormatException {
      if (module != null && module.isNamed()) {
        return null;
      }
      return delegate.transform(loader, name, classBeingRedefined, protectionDomain, bytes);
    }
  }
}
