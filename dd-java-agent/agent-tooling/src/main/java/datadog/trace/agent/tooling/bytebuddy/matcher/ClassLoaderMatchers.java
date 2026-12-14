package datadog.trace.agent.tooling.bytebuddy.matcher;

import static datadog.trace.bootstrap.AgentClassLoading.PROBING_CLASSLOADER;
import static net.bytebuddy.matcher.ElementMatchers.any;

import datadog.instrument.utils.ClassLoaderValue;
import datadog.trace.api.InstrumenterConfig;
import datadog.trace.api.Tracer;
import datadog.trace.bootstrap.PatchLogger;
import datadog.trace.util.Strings;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import net.bytebuddy.matcher.ElementMatcher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class ClassLoaderMatchers {
  private static final Logger log = LoggerFactory.getLogger(ClassLoaderMatchers.class);

  public static final ElementMatcher.Junction<ClassLoader> ANY_CLASS_LOADER = any();

  private static final ClassLoader BOOTSTRAP_CLASSLOADER = null;

  private static final Set<String> EXCLUDED_CLASSLOADER_NAMES =
      InstrumenterConfig.get().getExcludedClassLoaders();

  private static final boolean CHECK_EXCLUDES = !EXCLUDED_CLASSLOADER_NAMES.isEmpty();

  /** A private constructor that must not be invoked. */
  private ClassLoaderMatchers() {
    throw new UnsupportedOperationException();
  }

  public static boolean canSkipClassLoaderByName(final ClassLoader loader) {
    String classLoaderName = loader.getClass().getName();
    switch (classLoaderName) {
      case "org.codehaus.groovy.runtime.callsite.CallSiteClassLoader":
      case "sun.reflect.DelegatingClassLoader":
      case "jdk.internal.reflect.DelegatingClassLoader":
      case "org.jvnet.hk2.internal.DelegatingClassLoader":
      case "clojure.lang.DynamicClassLoader":
      case "org.apache.cxf.common.util.ASMHelper$TypeHelperClassLoader":
      case "com.ibm.xml.xlxp2.jaxb.codegen.AbstractGeneratedStubFactory$RootStubClassLoader":
      case "sun.misc.Launcher$ExtClassLoader":
      case "org.springframework.context.support.ContextTypeMatchClassLoader$ContextOverridingClassLoader":
      case "org.openjdk.nashorn.internal.runtime.ScriptLoader":
      case "jdk.nashorn.internal.runtime.ScriptLoader":
      case "org.codehaus.janino.ByteArrayClassLoader":
      case "org.codehaus.commons.compiler.util.reflect.ByteArrayClassLoader":
      case "org.eclipse.persistence.internal.jaxb.JaxbClassLoader":
      case "com.alibaba.fastjson.util.ASMClassLoader":
      case "datadog.trace.bootstrap.DatadogClassLoader":
      case "datadog.trace.bootstrap.InstrumentationClassLoader":
      // gosu (Guidewire) single-serving loader, one per evaluated program
      case "gw.internal.gosu.compiler.SingleServingGosuClassLoader":
      // drools
      case "org.drools.core.rule.PackageClassLoader":
      case "org.drools.wiring.dynamic.PackageClassLoader":
      case "org.drools.core.rule.JavaDialectRuntimeData$PackageClassLoader":
      case "org.drools.wiring.dynamic.DynamicProjectClassLoader$DefaultInternalTypesClassLoader":
        return true;
    }
    if (CHECK_EXCLUDES) {
      return EXCLUDED_CLASSLOADER_NAMES.contains(classLoaderName);
    }
    return false;
  }

  public static boolean incompatibleClassLoader(final ClassLoader loader) {
    return loader != BOOTSTRAP_CLASSLOADER && hasClassCache.get(loader).incompatible();
  }

  /**
   * NOTICE: Does not match the bootstrap classpath. Don't use with classes expected to be on the
   * bootstrap.
   *
   * @param className the className to match.
   * @return true if class is available as a resource, not on the bootstrap classloader.
   */
  public static ElementMatcher.Junction<ClassLoader> hasClassNamed(String className) {
    synchronized (hasClassMatchers) {
      ElementMatcher.Junction<ClassLoader> matcher = hasClassMatchers.get(className);
      if (null == matcher) {
        // each matcher is given an id based on where to find its resource-name in the sequence
        String[] names = hasClassResourceNames;
        matcher = new HasClassMatcher(names.length);
        String[] extended = Arrays.copyOf(names, names.length + 1);
        extended[names.length] = Strings.getResourceName(className);
        hasClassResourceNames = extended; // publish the name before the matcher that uses it
        hasClassMatchers.put(className, matcher);
      }
      return matcher;
    }
  }

  /**
   * NOTICE: Does not match the bootstrap classpath. Don't use with classes expected to be on the
   * bootstrap.
   *
   * @param classNames the classNames to match.
   * @return true if any class is available as a resource and not the bootstrap classloader.
   */
  public static ElementMatcher.Junction<ClassLoader> hasClassNamedOneOf(
      final String... classNames) {
    ElementMatcher<ClassLoader>[] matchers = new ElementMatcher[classNames.length];
    for (int i = 0; i < matchers.length; i++) {
      matchers[i] = hasClassNamed(classNames[i]);
    }
    return new ElementMatcher.Junction.Disjunction<>(matchers);
  }

  public static void resetState() {
    hasClassCache.clear();
  }

  /**
   * TODO: this turns out to be useless with OSGi: {@code
   * org.eclipse.osgi.internal.loader.BundleLoader#isRequestFromVM} returns {@code true} when class
   * loading is issued from this check and {@code false} for 'real' class loads. We should come up
   * with some sort of hack to avoid this problem.
   */
  private static boolean delegatesToBootstrap(final ClassLoader loader) {
    boolean delegates = true;
    if (!loadsExpectedClass(loader, Tracer.class)) {
      log.debug("Loader {} failed to delegate to bootstrap dd-trace-api class", loader);
      delegates = false;
    }
    if (!loadsExpectedClass(loader, PatchLogger.class)) {
      log.debug("Loader {} failed to delegate to bootstrap agent-bootstrap class", loader);
      delegates = false;
    }
    return delegates;
  }

  private static boolean loadsExpectedClass(
      final ClassLoader loader, final Class<?> expectedClass) {
    try {
      return loader.loadClass(expectedClass.getName()) == expectedClass;
    } catch (final Throwable ignored) {
      return false;
    }
  }

  /** Mapping of class-name to has-class matcher (guarded by itself). */
  static final Map<String, ElementMatcher.Junction<ClassLoader>> hasClassMatchers = new HashMap<>();

  /**
   * Sequence of class resource-names, in order of assigned hasClassId. Replaced, not changed, when
   * a name is added: matchers can be added after installation, e.g. by lazily loaded modules.
   */
  static volatile String[] hasClassResourceNames = new String[0];

  /** Cache of classloader-instance -> has-class mask. */
  static final ClassLoaderValue<HasClassMask> hasClassCache =
      new ClassLoaderValue<HasClassMask>() {
        @Override
        protected HasClassMask computeValue(ClassLoader cl) {
          return new HasClassMask(cl);
        }
      };

  /**
   * The has-class results for one class loader. Names added after the results were first computed
   * are probed when first asked about, so a matcher created later (e.g. by a lazily loaded module)
   * still sees the classes the loader has. It doesn't keep the loader: it's the value cached for
   * that loader, so a strong reference back to it would keep the loader from being collected.
   */
  static final class HasClassMask {
    // the results for the first 'checked' names; replaced together when names are added
    private volatile Results results;

    HasClassMask(ClassLoader loader) {
      String[] names = hasClassResourceNames;
      this.results =
          new Results(buildHasClassMask(loader, names, 0, NO_CLASS_NAME_MATCHES), names.length);
    }

    boolean has(ClassLoader loader, int hasClassId) {
      Results current = results;
      if (hasClassId >= current.checked) {
        current = extend(loader, hasClassId);
      }
      return current.mask.get(hasClassId);
    }

    boolean incompatible() {
      return results.mask == INCOMPATIBLE_CLASS_LOADER;
    }

    private synchronized Results extend(ClassLoader loader, int hasClassId) {
      Results current = results;
      if (hasClassId < current.checked || current.mask == INCOMPATIBLE_CLASS_LOADER) {
        return current;
      }
      String[] names = hasClassResourceNames;
      BitSet extended = buildHasClassMask(loader, names, current.checked, current.mask);
      return results = new Results(extended, names.length);
    }
  }

  private static final class Results {
    final BitSet mask;
    final int checked;

    Results(BitSet mask, int checked) {
      this.mask = mask;
      this.checked = checked;
    }
  }

  /** Distinct result used to mark an incompatible classloader that the tracer should skip. */
  static final BitSet INCOMPATIBLE_CLASS_LOADER = new BitSet();

  static final BitSet NO_CLASS_NAME_MATCHES = new BitSet();

  /**
   * Probes {@code loader} for {@code names} from index {@code from} on, adding the hits to a copy
   * of {@code known} (the results for the names before {@code from}); {@code known} is returned as
   * it is if nothing new is found.
   */
  static BitSet buildHasClassMask(ClassLoader loader, String[] names, int from, BitSet known) {
    if (known == INCOMPATIBLE_CLASS_LOADER || !delegatesToBootstrap(loader)) {
      // when ClassloadingInstrumentation is active this check is not strictly required,
      // because that instrumentation forces all class loaders to load classes covered by
      // Constants.BOOTSTRAP_PACKAGE_PREFIXES directly from the bootstrap class loader
      return INCOMPATIBLE_CLASS_LOADER;
    }
    PROBING_CLASSLOADER.begin();
    try {
      BitSet hasClassMask = known;
      for (int hasClassId = names.length - 1; hasClassId >= from; hasClassId--) {
        try {
          if (loader.getResource(names[hasClassId]) != null) {
            if (hasClassMask == known) {
              hasClassMask = (BitSet) known.clone(); // never change a published mask
            }
            hasClassMask.set(hasClassId);
          }
        } catch (final Throwable ignored) {
          // continue to next check
        }
      }
      return hasClassMask;
    } finally {
      PROBING_CLASSLOADER.end();
    }
  }

  static final class HasClassMatcher extends ElementMatcher.Junction.ForNonNullValues<ClassLoader> {
    private final int hasClassId;

    private HasClassMatcher(int hasClassId) {
      this.hasClassId = hasClassId;
    }

    @Override
    protected boolean doMatch(final ClassLoader loader) {
      return hasClassCache.get(loader).has(loader, hasClassId);
    }
  }
}
