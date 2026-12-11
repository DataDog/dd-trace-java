package datadog.trace.util;

import static java.util.Collections.emptyMap;
import static java.util.Collections.emptySet;

import java.lang.instrument.Instrumentation;
import java.lang.reflect.AnnotatedElement;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** Use standard API to work with JPMS modules on Java9+. */
@SuppressWarnings("Since15")
public final class JDK9ModuleAccess {

  /** Retrieves a class-loader's unnamed module. */
  public static AnnotatedElement getUnnamedModule(ClassLoader cl) {
    return cl.getUnnamedModule();
  }

  /** Returns {@code true} if the first module can read the second module. */
  public static boolean canRead(AnnotatedElement module, AnnotatedElement anotherModule) {
    return ((java.lang.Module) module).canRead((java.lang.Module) anotherModule);
  }

  /** Adds extra module reads to the given module. */
  @SuppressWarnings({"rawtypes", "unchecked"})
  public static void addModuleReads(
      Instrumentation inst, AnnotatedElement module, Set<AnnotatedElement> extraReads) {
    inst.redefineModule(
        (java.lang.Module) module,
        (Set) extraReads,
        emptyMap(),
        emptyMap(),
        emptySet(),
        emptyMap());
  }

  /** Exports specific packages of a named module to a classloader's unnamed module. */
  @SuppressWarnings({"rawtypes", "unchecked"})
  public static void exportModuleToUnnamedModule(
      Instrumentation inst,
      String moduleName,
      String[] packageNames,
      ClassLoader targetClassLoader) {
    java.util.Optional<java.lang.Module> optModule =
        java.lang.ModuleLayer.boot().findModule(moduleName);
    if (!optModule.isPresent()) {
      return;
    }
    java.lang.Module module = optModule.get();
    java.lang.Module unnamedModule = targetClassLoader.getUnnamedModule();

    Set<java.lang.Module> target = Collections.singleton(unnamedModule);
    Map<String, Set<java.lang.Module>> extraExports = new HashMap<>();
    for (String packageName : packageNames) {
      extraExports.put(packageName, target);
    }

    inst.redefineModule(module, emptySet(), extraExports, emptyMap(), emptySet(), emptyMap());
  }

  /**
   * Opens specific packages of a named boot-layer module to the module of a class, for deep
   * reflection. Does nothing if the module isn't in the boot layer.
   */
  public static void openPackagesToModuleOf(
      Instrumentation inst, String moduleName, String[] packageNames, Class<?> target) {
    java.util.Optional<java.lang.Module> optModule =
        java.lang.ModuleLayer.boot().findModule(moduleName);
    if (!optModule.isPresent()) {
      return;
    }
    Set<java.lang.Module> targetModule = Collections.singleton(target.getModule());
    Map<String, Set<java.lang.Module>> extraOpens = new HashMap<>();
    for (String packageName : packageNames) {
      extraOpens.put(packageName, targetModule);
    }
    inst.redefineModule(
        optModule.get(), emptySet(), emptyMap(), extraOpens, emptySet(), emptyMap());
  }
}
