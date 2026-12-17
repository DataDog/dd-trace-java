//JAVA 25
//DEPS org.junit.platform:junit-platform-console-standalone:1.14.1
//DEPS org.yaml:snakeyaml:2.5

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.platform.console.ConsoleLauncher;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;

/** Run from the repository root with: jbang .gitlab/tests/CiBuilderImageTest.java */
public class CiBuilderImageTest {
  private static final Path ROOT = Path.of("").toAbsolutePath();
  private static final String SHA = "a".repeat(40);
  private static final List<String> VARIANTS = List.of("base", "8", "oracle8");

  @TempDir Path work;

  public static void main(String[] args) throws Exception {
    if (args.length > 0 && args[0].equals("fixture")) {
      fixture(args[1], Arrays.copyOfRange(args, 2, args.length));
      return;
    }
    ConsoleLauncher.main(
        new String[] {
          "execute", "--select-class", CiBuilderImageTest.class.getName(), "--disable-banner"
        });
  }

  @BeforeEach
  void prepare() throws Exception {
    Files.createDirectories(work.resolve(".gitlab"));
    Files.createDirectories(work.resolve("bin"));
    Files.createDirectories(work.resolve("tags"));
    Files.createDirectories(work.resolve("signed"));
    Files.copy(
        ROOT.resolve(".gitlab/ci-builder-image.sh"), work.resolve(".gitlab/ci-builder-image.sh"));
    Files.writeString(work.resolve("sha"), SHA);
    Files.writeString(work.resolve("variants"), String.join("\n", VARIANTS) + "\n");
    Files.writeString(work.resolve("generation"), "first");
    for (var command : List.of("git", "docker", "aws", "ddsign", "upstream")) {
      var file = work.resolve("bin").resolve(command);
      Files.writeString(
          file,
          """
          #!/bin/sh
          exec "$FIXTURE_JAVA" -cp "$FIXTURE_CLASSPATH" CiBuilderImageTest fixture %s "$@"
          """
              .formatted(command));
      assertTrue(file.toFile().setExecutable(true));
    }
  }

  @Test
  void cacheHitReusesDigestsForSigningAndIdentity() throws Exception {
    populate("first");
    buildBoth();
    assertEquals(0, run("publish").code());
    assertEquals(9, calls().stream().filter(s -> s.contains("imagetools inspect")).count());
    assertEquals(2, calls().stream().filter(s -> s.startsWith("ddsign sign")).count());
    assertFalse(calls().stream().anyMatch(s -> s.startsWith("upstream --merge")));
    assertFalse(calls().contains("upstream --check-cooldown"));
    assertEquals(expectedIdentity(), identity());

    var identity = identity();
    Files.writeString(work.resolve("calls"), "");
    assertEquals(0, run("publish").code());
    assertEquals(identity, identity());
    assertFalse(calls().stream().anyMatch(s -> s.startsWith("ddsign sign")));
  }

  @Test
  void partialTagSetRebuildChangesGradleIdentity() throws Exception {
    populate("first");
    buildBoth();
    assertEquals(0, run("publish").code());
    var oldIdentity = identity();
    Files.delete(work.resolve("tags/oracle8"));
    Files.writeString(work.resolve("generation"), "second");
    buildBoth();
    assertEquals(0, run("publish").code());
    assertNotEquals(oldIdentity, identity());
    assertEquals(expectedIdentity(), identity());
    assertTrue(calls().stream().anyMatch(s -> s.equals("upstream --merge")));
  }

  @Test
  void variantOrderDoesNotChangeGradleIdentity() throws Exception {
    populate("first");
    buildBoth();
    assertEquals(0, run("publish").code());
    var identity = identity();
    Files.writeString(work.resolve("variants"), "oracle8\n8\nbase\n");
    assertEquals(0, run("publish").code());
    assertEquals(identity, identity());
  }

  @Test
  void interruptedSigningCanBeRetriedWithoutRebuilding() throws Exception {
    populate("first");
    buildBoth();
    Files.createFile(work.resolve("fail-sign"));
    assertNotEquals(0, run("publish").code());
    assertFalse(Files.exists(work.resolve(".ci-builder/image.env")));
    Files.delete(work.resolve("fail-sign"));
    assertEquals(0, run("publish").code());
    assertEquals(expectedIdentity(), identity());
  }

  @Test
  void registryErrorsDoNotBecomeCacheMisses() throws Exception {
    Files.createFile(work.resolve("registry-error"));
    var result = run("build", "amd64");
    assertNotEquals(0, result.code());
    assertTrue(result.output().contains("Registry lookup failed"), result.output());
    assertFalse(calls().stream().anyMatch(s -> s.equals("upstream --build")));
  }

  @Test
  void mismatchedSourceCommitsStopPublication() throws Exception {
    populate("first");
    buildBoth();
    Files.writeString(work.resolve(".ci-builder/source-sha-arm64"), "b".repeat(40));
    var result = run("publish");
    assertNotEquals(0, result.code());
    assertTrue(result.output().contains("resolved different commits"), result.output());
    assertFalse(Files.exists(work.resolve(".ci-builder/image.env")));
  }

  @Test
  void branchRefsResolveAgainAndCommitRefsStayFixed() throws Exception {
    populate("first");
    assertEquals(0, run(Map.of("CI_BUILDER_SOURCE_REF", "master"), "build", "amd64").code());
    assertEquals(SHA, Files.readString(work.resolve(".ci-builder/source-sha-amd64")).strip());
    Files.writeString(work.resolve("sha"), "b".repeat(40));
    assertEquals(0, run(Map.of("CI_BUILDER_SOURCE_REF", "master"), "build", "amd64").code());
    assertEquals(
        "b".repeat(40), Files.readString(work.resolve(".ci-builder/source-sha-amd64")).strip());
    assertEquals(0, run("build", "amd64").code());
    assertEquals(SHA, Files.readString(work.resolve(".ci-builder/source-sha-amd64")).strip());
  }

  @Test
  void incompleteMergeCannotWriteImageEnvironment() throws Exception {
    buildBoth();
    Files.createFile(work.resolve("incomplete-merge"));
    var result = run("publish");
    assertNotEquals(0, result.code());
    assertTrue(result.output().contains("missing after merging"), result.output());
    assertFalse(Files.exists(work.resolve(".ci-builder/image.env")));
  }

  @Test
  void cooldownFailureStopsTagsAndOnlyExplicitOverrideBypassesIt() throws Exception {
    buildBoth();
    Files.createFile(work.resolve("cooldown-error"));
    assertNotEquals(0, run("publish").code());
    assertFalse(Files.exists(work.resolve(".ci-builder/image.env")));
    assertFalse(Files.exists(work.resolve("tags/base")));
    assertFalse(calls().contains("upstream --merge"));
    assertNotEquals(0, run(Map.of("CI_BUILDER_SKIP_COOLDOWN", "1"), "publish").code());
    assertEquals(0, run(Map.of("CI_BUILDER_SKIP_COOLDOWN", "true"), "publish").code());
    assertEquals(expectedIdentity(), identity());
  }

  @Test
  void consumerConfigurationPreservesDependenciesAndStageOrdering() throws Exception {
    var ci = yaml(ROOT.resolve(".gitlab-ci.yml"));
    assertEquals("ci-images", value(ci, "maven-central-pre-release-check", "stage"));
    assertEquals(
        List.of("publish-ci-builder-image"),
        values(node(ci, "maven-central-pre-release-check", "needs")));
    assertEquals("test-summary", value(ci, "aggregate_test_counts", "stage"));
    assertNull(node(ci, "aggregate_test_counts", "needs"));
    assertEquals(
        List.of("publish-ci-builder-image"),
        values(node(ci, "aggregate_test_counts", "dependencies")));
    assertNull(node(ci, "variables", "BUILDER_IMAGE_REPO"));
    assertNull(node(ci, "variables", "ORG_GRADLE_PROJECT_ciBuilderImage"));
    for (var tuple : ((MappingNode) ci).getValue()) {
      var needs = child(tuple.getValueNode(), "needs");
      if (needs instanceof SequenceNode sequence) {
        for (var entry : sequence.getValue()) {
          if ("publish-ci-builder-image".equals(scalar(child(entry, "job")))) {
            assertNotEquals("true", scalar(child(entry, "optional")));
          }
        }
      }
    }
    var jobs = yaml(ROOT.resolve(".gitlab/ci-builder-image.yml"));
    assertEquals("true", value(jobs, "build-ci-builder-image", "interruptible"));
    assertEquals(List.of("arch:amd64"), values(node(jobs, "publish-ci-builder-image", "tags")));
    assertEquals("false", value(jobs, ".ci-builder-image", "interruptible"));
    assertEquals(
        "java-ci-builder-publish", value(jobs, "publish-ci-builder-image", "resource_group"));
  }

  private void buildBoth() throws Exception {
    for (var arch : List.of("amd64", "arm64")) {
      var result = run("build", arch);
      assertEquals(0, result.code(), result.output());
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "registry.example:5000/team/builder:key-base",
        "registry.example/team/builder@sha256:abcdef",
        "registry.example/team/builder:key-base@sha256:abcdef"
      })
  void dashboardFilterUsesTheJobImage(String image) throws Exception {
    var helper =
        ((SequenceNode) child(yaml(ROOT.resolve(".gitlab-ci.yml")), ".container_info"))
            .getValue()
            .getFirst();
    var builder = new ProcessBuilder("bash", "-c", scalar(helper)).redirectErrorStream(true);
    builder.environment().put("CI_JOB_IMAGE", image);
    builder.environment().put("CI_JOB_STARTED_AT", "");
    builder.environment().put("POD_NAME", "fixture-pod");
    var process = builder.start();
    var output = new String(process.getInputStream().readAllBytes(), UTF_8);
    assertEquals(0, process.waitFor(), output);
    assertTrue(
        output.contains("image_name%3A%2A%2Fbuilder%20AND%20pod_name%3Afixture-pod"), output);
  }

  private record Result(int code, String output) {}

  private Result run(String... args) throws Exception {
    return run(Map.of(), args);
  }

  private Result run(Map<String, String> extra, String... args) throws Exception {
    var command = new ArrayList<>(List.of("bash", ".gitlab/ci-builder-image.sh"));
    command.addAll(List.of(args));
    var output = work.resolve(UUID.randomUUID() + ".log");
    var builder =
        new ProcessBuilder(command)
            .directory(work.toFile())
            .redirectErrorStream(true)
            .redirectOutput(output.toFile());
    var env = builder.environment();
    env.put("PATH", work.resolve("bin") + ":" + env.get("PATH"));
    env.put("FIXTURE_ROOT", work.toString());
    env.put("FIXTURE_JAVA", Path.of(System.getProperty("java.home"), "bin/java").toString());
    env.put("FIXTURE_CLASSPATH", System.getProperty("java.class.path"));
    env.put("CI_BUILDER_SOURCE_REF", SHA);
    env.put("DOCKER_HOST", "unix:///nonexistent-docker-daemon");
    env.putAll(extra);
    var process = builder.start();
    if (!process.waitFor(Duration.ofSeconds(60))) {
      process.destroyForcibly();
      throw new AssertionError("Timed out: " + command);
    }
    return new Result(process.exitValue(), Files.readString(output));
  }

  private List<String> calls() throws Exception {
    return Files.readAllLines(work.resolve("calls"));
  }

  private String identity() throws Exception {
    return Files.readAllLines(work.resolve(".ci-builder/image.env")).stream()
        .filter(s -> s.startsWith("ORG_GRADLE_PROJECT_ciBuilderImage="))
        .findFirst()
        .orElseThrow()
        .split("=", 2)[1];
  }

  private String expectedIdentity() throws Exception {
    var pairs = new TreeMap<String, String>();
    for (var variant : VARIANTS) {
      pairs.put(variant, digest(Files.readString(work.resolve("tags").resolve(variant))));
    }
    var text = new StringBuilder();
    pairs.forEach(
        (variant, digest) -> text.append(variant).append('=').append(digest).append('\n'));
    return digest(text.toString()).substring("sha256:".length());
  }

  private void populate(String generation) throws Exception {
    for (var variant : VARIANTS) {
      manifest(work, variant, generation);
    }
  }

  private static void manifest(Path root, String variant, String generation) throws Exception {
    var image = variant.equals("8") ? "base" : variant;
    Files.writeString(root.resolve("tags").resolve(variant), image + ":" + generation);
  }

  private static String digest(String text) throws Exception {
    return "sha256:"
        + HexFormat.of()
            .formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(UTF_8)));
  }

  private static Node yaml(Path file) throws Exception {
    try (var reader = Files.newBufferedReader(file)) {
      var options = new LoaderOptions();
      // The GitLab matrices use more aliases than SnakeYAML's default limit.
      options.setMaxAliasesForCollections(1000);
      return new Yaml(options).compose(reader);
    }
  }

  private static Node child(Node node, String key) {
    if (!(node instanceof MappingNode mapping)) return null;
    return mapping.getValue().stream()
        .filter(t -> key.equals(scalar(t.getKeyNode())))
        .map(t -> t.getValueNode())
        .findFirst()
        .orElse(null);
  }

  private static Node node(Node root, String... keys) {
    for (var key : keys) root = child(root, key);
    return root;
  }

  private static String scalar(Node node) {
    return node instanceof ScalarNode scalar ? scalar.getValue() : null;
  }

  private static String value(Node root, String... keys) {
    return scalar(node(root, keys));
  }

  private static List<String> values(Node node) {
    return ((SequenceNode) node).getValue().stream().map(CiBuilderImageTest::scalar).toList();
  }

  private static void fixture(String command, String[] args) throws Exception {
    var root = Path.of(System.getenv("FIXTURE_ROOT"));
    Files.writeString(
        root.resolve("calls"),
        command + " " + String.join(" ", args) + "\n",
        StandardOpenOption.CREATE,
        StandardOpenOption.APPEND);
    switch (command) {
      case "git" -> {
        if (args[0].equals("ls-remote")) {
          System.out.println(Files.readString(root.resolve("sha")) + "\t" + args[2]);
        } else if (args[2].equals("checkout")) {
          Files.copy(
              root.resolve("bin/upstream"),
              Path.of(args[1]).resolve("build"),
              StandardCopyOption.REPLACE_EXISTING);
        }
      }
      case "docker" -> {
        if (args[1].equals("create")) return;
        if (!List.of(args).contains("--raw")) throw new AssertionError("Unexpected Docker command");
        var ref = args[args.length - 1];
        var variant = ref.substring(ref.lastIndexOf('-') + 1);
        if (Files.exists(root.resolve("registry-error"))) {
          System.err.println("ERROR: authentication required");
          System.exit(1);
        }
        var tag = root.resolve("tags").resolve(variant);
        if (!Files.exists(tag)) {
          System.err.println("ERROR: " + ref + ": not found");
          System.exit(1);
        }
        System.out.print(Files.readString(tag));
      }
      case "aws" -> System.out.println("fixture-oracle-token");
      case "ddsign" -> {
        var digest = args[args.length - 1].split("@", 2)[1];
        var signature = root.resolve("signed").resolve(digest);
        if (args[0].equals("verify")) {
          if (!Files.exists(signature)) System.exit(1);
        } else {
          if (Files.exists(root.resolve("fail-sign"))) System.exit(1);
          Files.writeString(signature, "signed");
        }
      }
      case "upstream" -> {
        var action = args.length == 4 ? "--build" : args[4];
        Files.writeString(
            root.resolve("calls"), "upstream " + action + "\n", StandardOpenOption.APPEND);
        var variants = Files.readAllLines(root.resolve("variants"));
        switch (action) {
          case "--list-variants" -> variants.forEach(System.out::println);
          case "--push" -> {
            if (!"fixture-oracle-token".equals(System.getenv("ORACLE_JAVA8_TOKEN")))
              throw new AssertionError("Missing Oracle token");
            var dir = Path.of(System.getenv("DIGESTS_DIR"));
            Files.createDirectories(dir);
            Files.writeString(
                dir.resolve(System.getenv("PLATFORM").substring(6) + "-base.json"), "{}");
          }
          case "--merge" -> {
            for (var variant : variants) {
              if (!variant.equals("oracle8") || !Files.exists(root.resolve("incomplete-merge"))) {
                manifest(root, variant, Files.readString(root.resolve("generation")));
              }
            }
          }
          case "--check-cooldown" -> {
            if (Files.exists(root.resolve("cooldown-error"))) System.exit(1);
          }
          case "--build", "--test" -> {}
          default -> throw new AssertionError(action);
        }
      }
      default -> throw new AssertionError(command);
    }
  }
}
