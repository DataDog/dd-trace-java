import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

/**
 * Fixture tests for {@link ContractLookup}, each in a throwaway Git repository.
 *
 * <p>Run with {@code java tooling/contract-lookup/ContractLookupTest.java} on Java 22 or later (a
 * multi-file source launch, which finds {@code ContractLookup.java} beside it); it exits non-zero
 * if any test fails. Every method whose name starts with {@code test} is a test.
 *
 * <p>This deliberately doesn't use JUnit 5, the project default: the lookup is a source launcher
 * with no build step or classpath, and its tests run the same way, so CI needs only a JDK and Git.
 */
public final class ContractLookupTest {
  static final String CONTRACT = "internal-api/src/main/java/datadog/contract";
  static final String FUNCTION = "internal-api/src/main/java/datadog/trace/api/function";
  static final String LIB = "lib/src/main/java/lib";

  static final Map<String, String> BASE_FILES = new LinkedHashMap<>();

  static {
    BASE_FILES.put(
        CONTRACT + "/ImpliedFor.java",
        "package datadog.contract;\npublic @interface ImpliedFor {}\n");
    BASE_FILES.put(
        CONTRACT + "/StaticLifetime.java",
        "package datadog.contract;\n"
            + "@ImpliedFor(ClassValue.class)\n"
            + "public @interface StaticLifetime {}\n");
    BASE_FILES.put(
        CONTRACT + "/Singleton.java",
        "package datadog.contract;\npublic @interface Singleton {}\n");
    BASE_FILES.put(
        CONTRACT + "/SuppressPerfContract.java",
        "package datadog.contract;\npublic @interface SuppressPerfContract {}\n");
    BASE_FILES.put(
        FUNCTION + "/BackgroundOnly.java",
        "package datadog.trace.api.function;\npublic @interface BackgroundOnly {}\n");
    BASE_FILES.put(
        LIB + "/Cache.java",
        "package lib;\n"
            + "import datadog.trace.api.function.BackgroundOnly;\n"
            + "@BackgroundOnly\n"
            + "public final class Cache {\n"
            + "  public byte[] getUtf8(String s) { return null; }\n"
            + "}\n");
    BASE_FILES.put(
        LIB + "/Names.java", "package lib;\nclass Names extends ClassValue<String> {}\n");
    BASE_FILES.put(LIB + "/MoreNames.java", "package lib;\nclass MoreNames extends Names {}\n");
    BASE_FILES.put(LIB + "/Holder.java", "package lib;\nclass Holder {\n}\n");
    BASE_FILES.put(
        "lib/src/test/java/lib/HolderTest.java", "package lib;\nclass HolderTest {\n}\n");
  }

  Path repo;
  String base;

  void setUp() throws IOException {
    repo = Files.createTempDirectory("contract-lookup-test");
    git("init", "-q");
    for (Map.Entry<String, String> file : BASE_FILES.entrySet()) {
      write(file.getKey(), file.getValue());
    }
    commit();
    base = head();
  }

  void tearDown() throws IOException {
    try (Stream<Path> walk = Files.walk(repo)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.delete(path);
      }
    }
  }

  String git(String... args) {
    List<String> cmd = new ArrayList<>(List.of("git"));
    cmd.addAll(Arrays.asList(args));
    ContractLookup.Result result = ContractLookup.run(repo, cmd);
    if (result.code() != 0) {
      throw new AssertionError("git " + String.join(" ", args) + " failed: " + result.err());
    }
    return result.out();
  }

  String head() {
    return git("rev-parse", "HEAD").strip();
  }

  void write(String path, String text) throws IOException {
    Path file = repo.resolve(path);
    Files.createDirectories(file.getParent());
    Files.writeString(file, text);
  }

  void commit() {
    git("add", "-A");
    git("-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "-m", "c");
  }

  void addToHolder(String... lines) throws IOException {
    StringBuilder text = new StringBuilder("package lib;\nclass Holder {\n");
    for (String line : lines) {
      text.append("  ").append(line).append('\n');
    }
    write(LIB + "/Holder.java", text.append("}\n").toString());
  }

  List<String> lookup(String rev, List<String> paths) {
    return ContractLookup.lookup(new ContractLookup.Source(repo, rev), base, paths);
  }

  List<String> hits() {
    return hits(null, null);
  }

  List<String> hits(String rev, List<String> paths) {
    List<String> out = lookup(rev, paths);
    return out.subList(out.indexOf("== 3. Lines that use them") + 1, out.size());
  }

  // --- ported from the Python suite ---

  void testListsMarkedTypesAndImpliedSubtypes() {
    List<String> out = lookup(null, null);
    assertContains(out, "type Cache @BackgroundOnly " + LIB + "/Cache.java:3");
    assertContains(out, "implied ClassValue @ImpliedFor " + CONTRACT + "/StaticLifetime.java:2");
    assertContains(out, "implied Names (subtype)");
    assertContains(out, "implied MoreNames (subtype)");
  }

  void testAFieldOfAnImpliedSubtypeIsAHit() throws IOException {
    addToHolder("private final MoreNames names = new MoreNames();");
    assertEquals(
        List.of(
            LIB + "/Holder.java:3: [MoreNames]   private final MoreNames names = new MoreNames();"),
        hits());
  }

  void testUncommittedEditsCountUnlessACommitIsNamed() throws IOException {
    addToHolder("private final Names names = null;");
    assertEquals(1, hits().size());
    assertEquals(List.of(), hits("HEAD", null));
    commit();
    assertEquals(1, hits("HEAD", null).size());
  }

  void testAnAnnotatedFieldIsMarkedAndLaterUsesMatch() throws IOException {
    addToHolder("@datadog.contract.StaticLifetime private Object cache;");
    commit();
    base = head();
    assertContains(lookup(null, null), "field cache @StaticLifetime " + LIB + "/Holder.java:3");
    addToHolder("@datadog.contract.StaticLifetime private static Object cache;");
    assertEquals(
        List.of(
            LIB
                + "/Holder.java:3: [cache]   @datadog.contract.StaticLifetime private static Object"
                + " cache;"),
        hits());
  }

  void testACallThroughAParameterOfAMarkedTypeIsAHit() throws IOException {
    write(
        LIB + "/User.java",
        "package lib;\nclass User {\n"
            + "  static void use(Cache cache) {\n"
            + "    cache.getUtf8(\"x\");\n"
            + "  }\n}\n");
    commit();
    base = head();
    write(
        LIB + "/User.java",
        "package lib;\nclass User {\n"
            + "  static void use(Cache cache) {\n"
            + "    cache.getUtf8(\"x\");\n"
            + "    cache.getUtf8(\"y\");\n"
            + "  }\n}\n");
    assertEquals(List.of(LIB + "/User.java:5: [cache]     cache.getUtf8(\"y\");"), hits());
  }

  void testPathsModeCoversEveryLineOfTheFiles() {
    assertEquals(
        List.of(LIB + "/MoreNames.java:2: [MoreNames] class MoreNames extends Names {}"),
        hits(null, List.of(LIB + "/MoreNames.java")));
  }

  void testPathsModeReadsTheNamedCommit() throws IOException {
    addToHolder("private final Names names = null;");
    commit();
    addToHolder();
    assertEquals(List.of(), hits(null, List.of(LIB + "/Holder.java")));
    assertEquals(
        List.of(LIB + "/Holder.java:3: [Names]   private final Names names = null;"),
        hits("HEAD", List.of(LIB + "/Holder.java")));
  }

  void testAUserDiffConfigDoesNotHideHits() throws IOException {
    git("config", "diff.noprefix", "true");
    git("config", "color.diff", "always");
    addToHolder("private final Names names = null;");
    assertEquals(
        List.of(LIB + "/Holder.java:3: [Names]   private final Names names = null;"), hits());
  }

  void testTestsAndCommentsAreSkipped() throws IOException {
    write(
        "lib/src/test/java/lib/HolderTest.java",
        "package lib;\nclass HolderTest {\n  Names names;\n}\n");
    addToHolder("// Names are cached");
    assertEquals(List.of(), hits());
  }

  // --- review regressions (#13382) ---

  /** A package-private instance field is a holder, like a static one. */
  void testPackagePrivateInstanceFieldsAreHolders() throws IOException {
    addToHolder(
        "final Cache encodingCache = new Cache();", "static final Cache SHARED_CACHE = null;");
    commit();
    base = head();
    write(
        LIB + "/Encoder.java",
        "package lib;\nclass Encoder {\n"
            + "  void encode(Holder holder) {\n"
            + "    holder.encodingCache.getUtf8(\"x\");\n"
            + "    Holder.SHARED_CACHE.getUtf8(\"y\");\n"
            + "  }\n}\n");
    commit();
    assertContains(lookup(null, null), "SHARED_CACHE encodingCache");
    assertEquals(
        List.of(
            LIB + "/Encoder.java:4: [encodingCache]     holder.encodingCache.getUtf8(\"x\");",
            LIB + "/Encoder.java:5: [SHARED_CACHE]     Holder.SHARED_CACHE.getUtf8(\"y\");"),
        hits());
  }

  /** A subtype whose extends clause is on its own line is still found. */
  void testASubtypeDeclaredAcrossLinesIsFound() throws IOException {
    write(
        LIB + "/SplitNames.java",
        "package lib;\nclass SplitNames\n    extends ClassValue<String> {}\n");
    commit();
    base = head();
    assertContains(lookup(null, null), "implied SplitNames (subtype)");
    addToHolder("private final SplitNames split = null;");
    assertEquals(
        List.of(LIB + "/Holder.java:3: [SplitNames]   private final SplitNames split = null;"),
        hits());
  }

  /** Removing an exemption scans the whole file, though the diff adds no lines. */
  void testRemovingAContractAnnotationScansTheWholeFile() throws IOException {
    write(
        LIB + "/Registry.java",
        "package lib;\n"
            + "import datadog.contract.Singleton;\n"
            + "@Singleton\n"
            + "class Registry {\n"
            + "  private final Names names = new Names();\n"
            + "}\n");
    commit();
    base = head();
    write(
        LIB + "/Registry.java",
        "package lib;\n"
            + "import datadog.contract.Singleton;\n"
            + "class Registry {\n"
            + "  private final Names names = new Names();\n"
            + "}\n");
    assertEquals(
        List.of(LIB + "/Registry.java:4: [Names]   private final Names names = new Names();"),
        hits());
  }

  /** Removing a {@code @SuppressPerfContract} exemption also scans the whole file. */
  void testRemovingASuppressionScansTheWholeFile() throws IOException {
    write(
        LIB + "/Writer.java",
        "package lib;\n"
            + "import datadog.contract.SuppressPerfContract;\n"
            + "class Writer {\n"
            + "  @SuppressPerfContract(value = Names.class, reason = \"reset per payload\")\n"
            + "  private final Names names = new Names();\n"
            + "}\n");
    commit();
    base = head();
    write(
        LIB + "/Writer.java",
        "package lib;\n"
            + "import datadog.contract.SuppressPerfContract;\n"
            + "class Writer {\n"
            + "  private final Names names = new Names();\n"
            + "}\n");
    assertEquals(
        List.of(LIB + "/Writer.java:4: [Names]   private final Names names = new Names();"),
        hits());
  }

  /** So does removing a named annotation that is itself meta-annotated as a suppression. */
  void testRemovingANamedSuppressionScansTheWholeFile() throws IOException {
    write(
        LIB + "/PerPayload.java",
        "package lib;\n"
            + "import datadog.contract.SuppressPerfContract;\n"
            + "@SuppressPerfContract\n"
            + "@interface PerPayload {}\n");
    write(
        LIB + "/Writer.java",
        "package lib;\n"
            + "class Writer {\n"
            + "  @PerPayload\n"
            + "  private final Names names = new Names();\n"
            + "}\n");
    commit();
    base = head();
    write(
        LIB + "/Writer.java",
        "package lib;\nclass Writer {\n  private final Names names = new Names();\n}\n");
    assertEquals(
        List.of(LIB + "/Writer.java:3: [Names]   private final Names names = new Names();"),
        hits());
  }

  /** A method in a nested class is listed under that class, the name its callers write. */
  void testANestedClassMethodIsListedUnderItsOwnClass() throws IOException {
    write(
        LIB + "/Outer.java",
        "package lib;\nclass Outer {\n"
            + "  static final class Inner {\n"
            + "    static Cache of() { return null; }\n"
            + "  }\n}\n");
    commit();
    base = head();
    write(
        LIB + "/Caller.java",
        "package lib;\n"
            + "class Caller {\n"
            + "  Object c = Inner.of();\n"
            + "  Object d = Outer.Inner.of();\n"
            + "}\n");
    commit();
    assertContains(lookup(null, null), "Inner.of");
    assertEquals(
        List.of(
            LIB + "/Caller.java:3: [Inner.of]   Object c = Inner.of();",
            LIB + "/Caller.java:4: [Inner.of]   Object d = Outer.Inner.of();"),
        hits());
  }

  // --- review regressions (#13382, second round) ---

  /** A user's color.grep=always doesn't put escapes in the file names the lookup reads. */
  void testAColorGrepConfigDoesNotHideAnnotations() throws IOException {
    git("config", "color.grep", "always");
    git("config", "color.ui", "always");
    addToHolder("private final Names names = null;");
    assertEquals(
        List.of(LIB + "/Holder.java:3: [Names]   private final Names names = null;"), hits());
  }

  /** Git merging nearby hunks (diff.interHunkContext) doesn't shift the reported line numbers. */
  void testMergedHunksKeepLineNumbers() throws IOException {
    addToHolder("int a;", "int b;", "int c;");
    commit();
    base = head();
    git("config", "diff.interHunkContext", "5");
    addToHolder(
        "private final Names first = null;",
        "int a;",
        "int b;",
        "int c;",
        "private final Names second = null;");
    assertEquals(
        List.of(
            LIB + "/Holder.java:3: [Names]   private final Names first = null;",
            LIB + "/Holder.java:7: [Names]   private final Names second = null;"),
        hits());
  }

  /** Adding an annotation on its own line puts the unchanged declaration below it under a check. */
  void testAddingAContractAnnotationScansTheWholeFile() throws IOException {
    write(
        LIB + "/Registry.java",
        "package lib;\n"
            + "import datadog.contract.StaticLifetime;\n"
            + "class Registry {\n"
            + "  private final Names names = new Names();\n"
            + "}\n");
    commit();
    base = head();
    write(
        LIB + "/Registry.java",
        "package lib;\n"
            + "import datadog.contract.StaticLifetime;\n"
            + "class Registry {\n"
            + "  @StaticLifetime\n"
            + "  private final Names names = new Names();\n"
            + "}\n");
    assertEquals(
        List.of(LIB + "/Registry.java:5: [Names]   private final Names names = new Names();"),
        hits());
  }

  /** The annotations live in components/annotations now; their implied types are still found. */
  void testAnnotationsInTheAnnotationsModuleAreFound() throws IOException {
    String moved = "components/annotations/src/main/java/datadog/contract";
    Files.createDirectories(repo.resolve(moved));
    for (String name : List.of("ImpliedFor", "StaticLifetime", "Singleton", "SuppressPerfContract")) {
      git("mv", CONTRACT + "/" + name + ".java", moved + "/" + name + ".java");
    }
    commit();
    base = head();
    addToHolder("private final Names names = null;");
    assertEquals(
        List.of(LIB + "/Holder.java:3: [Names]   private final Names names = null;"), hits());
  }

  /** A production package named test is main code, unlike a test source set. */
  void testAProductionPackageNamedTestIsScanned() throws IOException {
    write(
        "lib/src/main/java/lib/test/Probe.java",
        "package lib.test;\nclass Probe {\n  lib.Names names;\n}\n");
    git("add", "lib/src/main/java/lib/test/Probe.java"); // a new file reaches the diff once added
    assertEquals(
        List.of("lib/src/main/java/lib/test/Probe.java:3: [Names]   lib.Names names;"), hits());
  }

  // --- a minimal runner ---

  static void assertEquals(Object expected, Object actual) {
    if (!Objects.equals(expected, actual)) {
      throw new AssertionError("expected:\n  " + expected + "\nbut was:\n  " + actual);
    }
  }

  static void assertContains(List<String> lines, String expected) {
    if (!lines.contains(expected)) {
      throw new AssertionError(
          "missing line:\n  " + expected + "\nin:\n  " + String.join("\n  ", lines));
    }
  }

  public static void main(String[] args) throws Exception {
    List<Method> tests =
        Arrays.stream(ContractLookupTest.class.getDeclaredMethods())
            .filter(m -> m.getName().startsWith("test"))
            .sorted(Comparator.comparing(Method::getName))
            .toList();
    int failures = 0;
    for (Method test : tests) {
      ContractLookupTest instance = new ContractLookupTest();
      instance.setUp();
      try {
        test.invoke(instance);
        System.out.println("PASS " + test.getName());
      } catch (InvocationTargetException e) {
        failures++;
        System.out.println("FAIL " + test.getName());
        e.getCause().printStackTrace(System.out);
      } finally {
        instance.tearDown();
      }
    }
    System.out.println(tests.size() - failures + " of " + tests.size() + " passed");
    if (failures > 0) {
      System.exit(1);
    }
  }
}
