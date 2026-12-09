package datadog.trace.agent.tooling.bytebuddy.matcher;

import static datadog.trace.agent.tooling.bytebuddy.matcher.MemberPattern.field;
import static datadog.trace.agent.tooling.bytebuddy.matcher.MemberPattern.method;
import static datadog.trace.agent.tooling.bytebuddy.matcher.MemberPattern.methodAnnotatedWith;
import static datadog.trace.agent.tooling.bytebuddy.matcher.MemberPattern.methodNamed;
import static net.bytebuddy.matcher.ElementMatchers.fieldType;
import static net.bytebuddy.matcher.ElementMatchers.isAnnotatedWith;
import static net.bytebuddy.matcher.ElementMatchers.isMethod;
import static net.bytebuddy.matcher.ElementMatchers.isPublic;
import static net.bytebuddy.matcher.ElementMatchers.isStatic;
import static net.bytebuddy.matcher.ElementMatchers.nameEndsWith;
import static net.bytebuddy.matcher.ElementMatchers.nameStartsWith;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.namedOneOf;
import static net.bytebuddy.matcher.ElementMatchers.not;
import static net.bytebuddy.matcher.ElementMatchers.returns;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.trace.agent.tooling.bytebuddy.SharedTypePools;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import net.bytebuddy.description.ByteCodeElement;
import net.bytebuddy.description.field.FieldDescription;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class MemberPatternTest {

  /** Real classes whose declared members are compared under both matchers. */
  private static final Class<?>[] CORPUS = {
    String.class,
    StringBuilder.class,
    Thread.class,
    java.util.ArrayList.class,
    java.util.HashMap.class,
    java.util.Arrays.class,
    java.util.Collections.class,
    java.util.concurrent.ConcurrentHashMap.class,
    java.util.concurrent.CompletableFuture.class,
    java.util.concurrent.ForkJoinTask.class,
    java.util.Date.class,
    net.bytebuddy.description.type.TypeDescription.AbstractBase.class,
    net.bytebuddy.matcher.ElementMatchers.class,
    MemberPattern.class
  };

  private static final List<MethodDescription.InDefinedShape> METHODS = new ArrayList<>();
  private static final List<FieldDescription.InDefinedShape> FIELDS = new ArrayList<>();

  @BeforeAll
  static void loadCorpus() {
    SharedTypePools.registerIfAbsent(SharedTypePools.simpleCache());
    for (Class<?> type : CORPUS) {
      TypeDescription description = TypeDescription.ForLoadedType.of(type);
      METHODS.addAll(description.getDeclaredMethods());
      FIELDS.addAll(description.getDeclaredFields());
    }
  }

  @TableTest({
    "scenario                   | pattern                  | descriptor                                 | matches",
    "two of anything            | '(??)?'                  | '(IJ)V'                                    | true   ",
    "two objects                | '(??)?'                  | '(Ljava/lang/String;[[I)Ljava/util/List;'  | true   ",
    "too few                    | '(??)?'                  | '(I)V'                                     | false  ",
    "too many                   | '(??)?'                  | '(III)V'                                   | false  ",
    "none                       | '()?'                    | '()Ljava/lang/Object;'                     | true   ",
    "none but has one           | '()?'                    | '(Z)V'                                     | false  ",
    "typed first then rest      | '(Ljava/lang/String;*)V' | '(Ljava/lang/String;IJ)V'                  | true   ",
    "typed first only           | '(Ljava/lang/String;*)V' | '(Ljava/lang/String;)V'                    | true   ",
    "wrong first type           | '(Ljava/lang/String;*)V' | '(Ljava/lang/Object;)V'                    | false  ",
    "prefix of a longer type    | '(Ljava/lang/String;*)V' | '(Ljava/lang/StringBuilder;)V'             | false  ",
    "wrong return               | '(Ljava/lang/String;*)V' | '(Ljava/lang/String;)I'                    | false  ",
    "any params literal return  | '(*)Ljava/lang/String;'  | '(IJLjava/lang/Object;)Ljava/lang/String;' | true   ",
    "array parameter            | '([Ljava/lang/Object;)?' | '([Ljava/lang/Object;)V'                   | true   ",
    "array vs element           | '([Ljava/lang/Object;)?' | '(Ljava/lang/Object;)V'                    | false  ",
    "class name with paren char | '(?)V'                   | '(La/b);)V'                                | true   "
  })
  void descriptorPatterns(String pattern, String descriptor, boolean matches) {
    assertEquals(matches, method("m", pattern).matchesDescriptor(descriptor));
  }

  @Test
  void namePatterns() {
    assertTrue(method("block*").matchesName("blockFirst"));
    assertTrue(method("block*").matchesName("block"));
    assertFalse(method("block*").matchesName("bloc"));
    assertTrue(method("*Async").matchesName("thenApplyAsync"));
    assertFalse(method("*Async").matchesName("Asyn"));
    assertTrue(methodNamed("exec", "run", "invoke").matchesName("run"));
    assertFalse(methodNamed("exec", "run", "invoke").matchesName("runs"));
    assertFalse(methodNamed("exec", "run", "invoke").matchesName("ru"));
    String longName = "aVeryLongMethodNameThatIsDefinitelyLongerThanSixtyThreeCharactersInTotal";
    assertTrue(methodNamed("x", longName).matchesName(longName));
    assertFalse(methodNamed("x", longName).matchesName(longName + "2"));
    assertTrue(method("*").matchesName(""));
  }

  @Test
  void invalidPatterns() {
    assertThrows(IllegalArgumentException.class, () -> method("a*b"));
    assertThrows(IllegalArgumentException.class, () -> method("*a*"));
    assertThrows(IllegalArgumentException.class, () -> methodNamed("a", "b*"));
    assertThrows(IllegalArgumentException.class, () -> method("m", "(*?)V"));
    assertThrows(IllegalArgumentException.class, () -> method("m", "(?)"));
    assertThrows(IllegalArgumentException.class, () -> field("f", "?"));
  }

  @Test
  void exactNamesMatchByteBuddy() {
    for (String name : methodNames()) {
      if (name.startsWith("<")) {
        continue; // isMethod() excludes constructors, method("<init>") deliberately doesn't
      }
      assertSameMethods(isMethod().and(named(name)), method(name));
    }
  }

  @Test
  void nameSetsMatchByteBuddy() {
    assertSameMethods(
        isMethod().and(namedOneOf("get", "put", "remove", "compute")),
        methodNamed("get", "put", "remove", "compute"));
    assertSameMethods(
        isMethod().and(namedOneOf("exec", "fork", "join", "invoke")),
        methodNamed("exec", "fork", "join", "invoke"));
  }

  @Test
  void prefixesAndSuffixesMatchByteBuddy() {
    for (String prefix : new String[] {"get", "set", "is", "to", "compute", "re", "then"}) {
      assertSameMethods(isMethod().and(nameStartsWith(prefix)), method(prefix + "*"));
    }
    for (String suffix : new String[] {"Async", "All", "Of", "s"}) {
      assertSameMethods(isMethod().and(nameEndsWith(suffix)), method("*" + suffix));
    }
  }

  @Test
  void parameterCountsMatchByteBuddy() {
    for (String name : methodNames()) {
      if (name.startsWith("<")) {
        continue;
      }
      for (int count = 0; count <= 3; count++) {
        StringBuilder pattern = new StringBuilder("(");
        for (int i = 0; i < count; i++) {
          pattern.append('?');
        }
        assertSameMethods(
            named(name).and(takesArguments(count)), method(name, pattern.append(")?").toString()));
      }
    }
  }

  @Test
  void typedParametersAndReturnsMatchByteBuddy() {
    assertSameMethods(
        takesArguments(2).and(takesArgument(0, String.class)),
        method("*", "(Ljava/lang/String;?)?"));
    assertSameMethods(takesArgument(0, String.class), method("*", "(Ljava/lang/String;*)?"));
    assertSameMethods(takesArgument(0, Object[].class), method("*", "([Ljava/lang/Object;*)?"));
    assertSameMethods(returns(void.class), method("*", "(*)V"));
    assertSameMethods(returns(String.class), method("*", "(*)Ljava/lang/String;"));
    assertSameMethods(takesArguments(0).and(returns(int.class)), method("*", "()I"));
  }

  @Test
  void flagsMatchByteBuddy() {
    assertSameMethods(not(isStatic()), method("*").notStatic());
    assertSameMethods(
        isMethod().and(named("valueOf")).and(not(isStatic())), method("valueOf").notStatic());
  }

  @Test
  void flagsCombine() {
    int publicFlag = 0x0001;
    assertSameMethods(
        not(isStatic()).and(isPublic()), method("*").notStatic().withFlags(publicFlag, publicFlag));
    assertSameMethods(
        not(isStatic()).and(isPublic()), method("*").withFlags(publicFlag, publicFlag).notStatic());
    assertThrows(
        IllegalArgumentException.class, () -> method("*").notStatic().withFlags(0x0008, 0x0008));
  }

  @Test
  void annotationsMatchByteBuddy() {
    assertSameMethods(
        isAnnotatedWith(named("java.lang.Deprecated")),
        methodAnnotatedWith("java.lang.Deprecated"));
    assertSameMethods(
        isAnnotatedWith(namedOneOf("java.lang.Deprecated", "java.lang.SafeVarargs")),
        methodAnnotatedWith("java.lang.Deprecated", "java.lang.SafeVarargs"));
    assertTrue(
        countMatches(methodAnnotatedWith("java.lang.SafeVarargs")) > 0, "corpus has positives");
  }

  @Test
  void fieldsMatchByteBuddy() {
    TreeSet<String> names = new TreeSet<>();
    for (FieldDescription.InDefinedShape f : FIELDS) {
      names.add(f.getName());
    }
    for (String name : names) {
      assertSameFields(named(name), field(name));
    }
    for (FieldDescription.InDefinedShape f : FIELDS) {
      TypeDescription type = f.getType().asErasure();
      if (type.isPrimitive() || type.isArray()) {
        continue;
      }
      assertSameFields(
          named(f.getName()).and(fieldType(named(type.getName()))),
          field(f.getName(), "L" + type.getInternalName() + ";"));
    }
  }

  private static TreeSet<String> methodNames() {
    TreeSet<String> names = new TreeSet<>();
    for (MethodDescription.InDefinedShape m : METHODS) {
      names.add(m.getInternalName());
    }
    return names;
  }

  private static void assertSameMethods(
      ElementMatcher<? super MethodDescription> expected, MemberPattern actual) {
    for (MethodDescription.InDefinedShape m : METHODS) {
      assertEquals(
          expected.matches(m), actual.matches(m), () -> actual + " vs " + expected + " on " + m);
    }
  }

  private static void assertSameFields(
      ElementMatcher<? super FieldDescription> expected, MemberPattern actual) {
    for (FieldDescription.InDefinedShape f : FIELDS) {
      assertEquals(
          expected.matches(f), actual.matches(f), () -> actual + " vs " + expected + " on " + f);
    }
  }

  private static int countMatches(MemberPattern pattern) {
    int n = 0;
    for (ByteCodeElement.Member m : METHODS) {
      if (pattern.matches(m)) {
        n++;
      }
    }
    return n;
  }

  /** A pattern with an object type missing its ';' is our bug: it trips an assertion. */
  @Test
  void aMalformedPatternTripsAnAssertion() {
    assertThrows(AssertionError.class, () -> method("m", "(Ljava/lang/String*)V"));
  }

  /**
   * Exact descriptors and literal types aren't parsed when matching, so a typo such as dots for
   * slashes would silently never match; it trips an assertion instead.
   */
  @Test
  void aMalformedExactDescriptorTripsAnAssertion() {
    assertThrows(AssertionError.class, () -> field("f", "Ljava.lang.String;"));
    assertThrows(AssertionError.class, () -> field("f", "Q"));
    assertThrows(AssertionError.class, () -> field("f", "V"));
    assertThrows(AssertionError.class, () -> method("m", "(Ljava.lang.String;)V"));
    assertThrows(AssertionError.class, () -> method("m", "(I)Ljava.lang.Object;"));
    assertThrows(AssertionError.class, () -> method("m", "(?)Lfoo"));
  }

  /** The well-formed descriptors the integrations register stay accepted. */
  @Test
  void wellFormedDescriptorsAreAccepted() {
    field("top", "I");
    field("_contentParameters", "Lorg/eclipse/jetty/util/MultiMap;");
    field("values", "[[J");
    method("visitLdcInsn", "(Ljava/lang/Object;)?");
    method("m", "(I[Ljava/lang/String;)V");
    method("m", "(?*)[I");
    method("loadEvaluatorClass", "()?");
  }

  /**
   * A class's descriptor with an object type missing its ';' doesn't match, promptly: the JVM will
   * reject the class anyway, and a trailing '*' must not loop back to the start.
   */
  @Test
  void aMalformedDescriptorDoesNotMatch() {
    assertTimeoutPreemptively(
        Duration.ofSeconds(1),
        () -> {
          assertFalse(method("m", "(*)V").matchesDescriptor("(Lfoo)V"));
          assertFalse(method("m", "(?)V").matchesDescriptor("(Lfoo)V"));
          assertFalse(method("m", "(I*)V").matchesDescriptor("(ILfoo)V"));
        });
  }
}
