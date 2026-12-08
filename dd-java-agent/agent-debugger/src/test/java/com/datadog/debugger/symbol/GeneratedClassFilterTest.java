package com.datadog.debugger.symbol;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class GeneratedClassFilterTest {
  @Test
  void filterOut() {
    GeneratedClassFilter filter = new GeneratedClassFilter();
    assertFalse(filter.filterOut(null));
    assertFalse(
        filter.filterOut(
            Scope.builder(ScopeType.CLASS, "com/example/Foo.java", 1, 10)
                .name("com.example.Foo")
                .build()));
    assertTrue(
        filter.filterOut(
            Scope.builder(ScopeType.CLASS, "<generated>", 0, 0)
                .name("GregorSamsa_Common$_$0x24$optimize4308085")
                .build()));
    assertTrue(
        filter.filterOut(
            Scope.builder(ScopeType.CLASS, "org/python/pycode/<string>", 9, 2014)
                .name("org.python.pycode._pyx24962")
                .build()));
    assertTrue(
        filter.filterOut(
            Scope.builder(ScopeType.CLASS, "io/trino/$gen/null", 0, 0)
                .name("io.trino.$gen.PageFilter_20261119_080849_5909")
                .build()));
    assertTrue(
        filter.filterOut(
            Scope.builder(ScopeType.CLASS, "NO_SOURCE_FILE", 0, 0).name("user$eval4242").build()));
    assertFalse(
        filter.filterOut(
            Scope.builder(ScopeType.CLASS, "my/app/jobs.clj", 1, 20)
                .name("my.app.jobs$match_score")
                .build()));
    assertFalse(
        filter.filterOut(
            Scope.builder(ScopeType.CLASS, "com/example/$gen/Foo.java", 1, 10)
                .name("com.example.$gen.Foo")
                .build()));
    // Only classes are filtered out: their methods go with them.
    assertFalse(
        filter.filterOut(
            Scope.builder(ScopeType.METHOD, "<generated>", 0, 0).name("test").build()));
  }
}
