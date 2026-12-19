package datadog.trace.bootstrap;

import datadog.instrument.classinject.ClassInjector;
import java.security.ProtectionDomain;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Defines classes the agent generates into an existing class loader, or declines.
 *
 * <p>Code that generates classes at run time must survive a definition that fails: the JVM may be
 * at its metaspace or heap limit, the bytes may not verify, or a security manager may refuse. So
 * {@link #defineOrNull} never throws. It returns {@code null}, and the caller keeps its original
 * behavior. A failure is never remembered, so a later attempt can succeed once the cause has gone
 * away; when to retry is the caller's decision.
 *
 * <p>Definition goes through {@link ClassInjector}, which the agent enables at startup. Callers
 * should pass the protection domain of the class the generated one belongs with: same loader and
 * package gives it package access, and a matching domain keeps signed packages consistent.
 */
public final class ClassDefiner {
  private static final Logger log = LoggerFactory.getLogger(ClassDefiner.class);

  private static final AtomicLong DEFINED = new AtomicLong();
  private static final AtomicLong DECLINED = new AtomicLong();

  private ClassDefiner() {}

  /**
   * Defines {@code name} from {@code bytes} in {@code domain}'s class loader.
   *
   * <p>If the loader already defined the same name, returns that class instead. {@link
   * ClassInjector} does this itself; a {@link LinkageError} from a racing definition is handled the
   * same way, as a backstop.
   *
   * @param name the binary name, such as {@code com.example.Foo$Bar}
   * @return the defined class, or {@code null} if it can't be defined now
   */
  public static Class<?> defineOrNull(String name, byte[] bytes, ProtectionDomain domain) {
    ClassLoader loader = domain.getClassLoader();
    if (loader == null) {
      DECLINED.incrementAndGet();
      return null; // never define generated classes in the bootstrap loader
    }
    try {
      Class<?> defined = ClassInjector.injectClass(name, bytes, domain);
      DEFINED.incrementAndGet();
      return defined;
    } catch (LinkageError e) {
      Class<?> existing = definedBy(loader, name);
      if (existing != null) {
        return existing; // lost a race to define the same class
      }
      return decline(name, e);
    } catch (Throwable e) {
      return decline(name, e);
    }
  }

  /** The class named {@code name} if {@code loader} itself defined it, otherwise null. */
  private static Class<?> definedBy(ClassLoader loader, String name) {
    try {
      Class<?> found = Class.forName(name, false, loader);
      return found.getClassLoader() == loader ? found : null;
    } catch (Throwable e) {
      return null;
    }
  }

  private static Class<?> decline(String name, Throwable cause) {
    DECLINED.incrementAndGet();
    try {
      log.debug("Could not define generated class {}", name, cause);
    } catch (Throwable ignored) {
      // logging can fail too when memory is exhausted; declining must not
    }
    return null;
  }

  /** Number of definitions that returned a class, including one the loader already had. */
  public static long defined() {
    return DEFINED.get();
  }

  /** Number of definitions declined. */
  public static long declined() {
    return DECLINED.get();
  }
}
