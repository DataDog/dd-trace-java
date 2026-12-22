package datadog.trace.civisibility.source.index;

import static org.junit.jupiter.api.Assertions.assertEquals;

import datadog.trace.api.civisibility.domain.Language;
import org.tabletest.junit.Scenario;
import org.tabletest.junit.TableTest;

class LanguageDetectorTest {

  @TableTest({
    "scenario              | language",
    "JavaClass             | JAVA    ",
    "JavaChildClass        | JAVA    ",
    "JavaInterface         | JAVA    ",
    "JavaChildInterface    | JAVA    ",
    "JavaEnum              | JAVA    ",
    "JavaAnnotation        | JAVA    ",
    "GroovyClass           | GROOVY  ",
    "GroovyChildClass      | GROOVY  ",
    "GroovyInterface       | GROOVY  ",
    "GroovyChildInterface  | GROOVY  ",
    "GroovyEnum            | GROOVY  ",
    "GroovyAnnotation      | GROOVY  ",
    "ScalaClass            | SCALA   ",
    "ScalaChildClass       | SCALA   ",
    "ScalaCaseClass        | SCALA   ",
    "ScalaChildCaseClass   | SCALA   ",
    "ScalaObject$          | SCALA   ",
    "ScalaChildObject$     | SCALA   ",
    "ScalaCaseObject$      | SCALA   ",
    "ScalaChildCaseObject$ | SCALA   ",
    "ScalaTrait            | SCALA   ",
    "ScalaChildTrait       | SCALA   ",
    "KotlinClass           | KOTLIN  ",
    "KotlinChildClass      | KOTLIN  ",
    "KotlinInterface       | KOTLIN  ",
    "KotlinChildInterface  | KOTLIN  ",
    "KotlinEnum            | KOTLIN  ",
    "KotlinAnnotation      | KOTLIN  ",
    "KotlinObject          | KOTLIN  "
  })
  void detectLanguage(@Scenario String className, Language language) throws ClassNotFoundException {
    // fixtures are referenced by name: Groovy and Scala classes are not visible to javac
    Class<?> clazz =
        Class.forName(LanguageDetectorTest.class.getPackage().getName() + "." + className);
    LanguageDetector languageDetector = new LanguageDetector();

    assertEquals(language, languageDetector.detect(clazz));
  }
}
