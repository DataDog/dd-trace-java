package datadog.trace.civisibility.source.index;

import static org.junit.jupiter.api.Assertions.assertEquals;

import datadog.trace.api.civisibility.domain.Language;
import org.tabletest.junit.TableTest;

class LanguageDetectorTest {

  @TableTest({
    "scenario              | clazz                                                         | language",
    "JavaClass             | datadog.trace.civisibility.source.index.JavaClass             | JAVA    ",
    "JavaChildClass        | datadog.trace.civisibility.source.index.JavaChildClass        | JAVA    ",
    "JavaInterface         | datadog.trace.civisibility.source.index.JavaInterface         | JAVA    ",
    "JavaChildInterface    | datadog.trace.civisibility.source.index.JavaChildInterface    | JAVA    ",
    "JavaEnum              | datadog.trace.civisibility.source.index.JavaEnum              | JAVA    ",
    "JavaAnnotation        | datadog.trace.civisibility.source.index.JavaAnnotation        | JAVA    ",
    "GroovyClass           | datadog.trace.civisibility.source.index.GroovyClass           | GROOVY  ",
    "GroovyChildClass      | datadog.trace.civisibility.source.index.GroovyChildClass      | GROOVY  ",
    "GroovyInterface       | datadog.trace.civisibility.source.index.GroovyInterface       | GROOVY  ",
    "GroovyChildInterface  | datadog.trace.civisibility.source.index.GroovyChildInterface  | GROOVY  ",
    "GroovyEnum            | datadog.trace.civisibility.source.index.GroovyEnum            | GROOVY  ",
    "GroovyAnnotation      | datadog.trace.civisibility.source.index.GroovyAnnotation      | GROOVY  ",
    "ScalaClass            | datadog.trace.civisibility.source.index.ScalaClass            | SCALA   ",
    "ScalaChildClass       | datadog.trace.civisibility.source.index.ScalaChildClass       | SCALA   ",
    "ScalaCaseClass        | datadog.trace.civisibility.source.index.ScalaCaseClass        | SCALA   ",
    "ScalaChildCaseClass   | datadog.trace.civisibility.source.index.ScalaChildCaseClass   | SCALA   ",
    "ScalaObject$          | datadog.trace.civisibility.source.index.ScalaObject$          | SCALA   ",
    "ScalaChildObject$     | datadog.trace.civisibility.source.index.ScalaChildObject$     | SCALA   ",
    "ScalaCaseObject$      | datadog.trace.civisibility.source.index.ScalaCaseObject$      | SCALA   ",
    "ScalaChildCaseObject$ | datadog.trace.civisibility.source.index.ScalaChildCaseObject$ | SCALA   ",
    "ScalaTrait            | datadog.trace.civisibility.source.index.ScalaTrait            | SCALA   ",
    "ScalaChildTrait       | datadog.trace.civisibility.source.index.ScalaChildTrait       | SCALA   ",
    "KotlinClass           | datadog.trace.civisibility.source.index.KotlinClass           | KOTLIN  ",
    "KotlinChildClass      | datadog.trace.civisibility.source.index.KotlinChildClass      | KOTLIN  ",
    "KotlinInterface       | datadog.trace.civisibility.source.index.KotlinInterface       | KOTLIN  ",
    "KotlinChildInterface  | datadog.trace.civisibility.source.index.KotlinChildInterface  | KOTLIN  ",
    "KotlinEnum            | datadog.trace.civisibility.source.index.KotlinEnum            | KOTLIN  ",
    "KotlinAnnotation      | datadog.trace.civisibility.source.index.KotlinAnnotation      | KOTLIN  ",
    "KotlinObject          | datadog.trace.civisibility.source.index.KotlinObject          | KOTLIN  "
  })
  void detectLanguage(Class<?> clazz, Language language) {
    LanguageDetector languageDetector = new LanguageDetector();

    assertEquals(language, languageDetector.detect(clazz));
  }
}
