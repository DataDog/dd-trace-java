package com.datadog.debugger.symbol;

/**
 * Filters out classes generated at runtime, which a service can define without bound (one per query
 * or per stylesheet compilation, say) and which have no source to put probes in.
 */
public class GeneratedClassFilter implements ScopeFilter {
  @Override
  public boolean filterOut(Scope scope) {
    if (scope == null || scope.getScopeType() != ScopeType.CLASS) {
      return false;
    }
    return hasPseudoSourceFile(scope.getSourceFile()) || isTrinoGenerated(scope.getName());
  }

  // Compilers name the source of code they generate with a pseudo file name: in angle brackets,
  // like "<generated>" (IBM's XSLT compiler) or "<string>" (Jython's exec), or NO_SOURCE_FILE
  // (Clojure's eval, which compiles a user$eval<N> class per evaluation).
  private static boolean hasPseudoSourceFile(String sourceFile) {
    if (sourceFile == null) {
      return false;
    }
    String fileName = sourceFile.substring(sourceFile.lastIndexOf('/') + 1);
    return (fileName.startsWith("<") && fileName.endsWith(">"))
        || fileName.equals("NO_SOURCE_FILE");
  }

  // Trino's bytecode generator defines a class per query in its $gen package, like
  // io.trino.$gen.PageFilter_20261119_080849_5909.
  private static boolean isTrinoGenerated(String className) {
    return className != null && className.startsWith("io.trino.$gen.");
  }
}
