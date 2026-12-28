import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar
import datadog.gradle.configureCompiler
import datadog.gradle.plugin.jardiff.JardiffTask
import datadog.gradle.plugin.testJvmConstraints.TestJvmConstraintsExtension
import me.champeau.gradle.japicmp.JapicmpTask
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.FieldVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.util.zip.ZipFile

plugins {
  `java-library`
  id("dd-trace-java.module.distributable.api")
  id("dd-trace-java.version-file")
  id("dd-trace-java.jmh-conventions")
}

description = "Datadog OpenFeature provider SDK."

// Set both JAR and Maven artifact name
val openFeatureArtifactId = "dd-openfeature"
base {
  archivesName.set(openFeatureArtifactId)
}

publishing {
  publications.withType<MavenPublication>().configureEach {
    artifactId = openFeatureArtifactId
  }
}

configure<TestJvmConstraintsExtension> {
  minJavaVersion.set(JavaVersion.VERSION_11)
}

// TODO: Cover these classes, then remove them from the coverage baseline (APMLP-2264)
extra["excludedClassesBranchCoverage"] = listOf(
  "com.datadog.openfeature.DebugLoggingHook",
  "com.datadog.openfeature.FlagEvalLoggingHook",
  "com.datadog.openfeature.FlagEvalMetrics",
  "com.datadog.openfeature.FlagEvalMetricsHook",
  "com.datadog.openfeature.Provider",
  "com.datadog.openfeature.SpanEnrichmentHook",
  "com.datadog.openfeature.internal.EventPipeline",
  "com.datadog.openfeature.internal.JsonWriting",
  "com.datadog.openfeature.internal.config.SdkVersion",
  "com.datadog.openfeature.internal.delivery.CdnConfigurationSource",
  "com.datadog.openfeature.internal.delivery.DirectIntakeTransport",
  "com.datadog.openfeature.internal.delivery.HttpCall",
  "com.datadog.openfeature.internal.delivery.RemoteConfigurationService",
  "com.datadog.openfeature.internal.delivery.Retries",
  "com.datadog.openfeature.internal.exposure.ExposureDeduplicationCache.Key",
  "com.datadog.openfeature.internal.exposure.ExposurePipeline.ExposureSerializingHandler",
  "com.datadog.openfeature.internal.flagevaluation.FlagEvalEvent",
  "com.datadog.openfeature.internal.flagevaluation.FlagEvaluationPipeline",
)
extra["excludedClassesInstructionCoverage"] = listOf(
  "com.datadog.openfeature.FlagEvalMetrics",
  "com.datadog.openfeature.SpanEnrichmentHook",
  "com.datadog.openfeature.internal.JsonWriting",
  "com.datadog.openfeature.internal.bridge.v1.HealthMetrics",
  "com.datadog.openfeature.internal.bridge.v1.SpanEnricher.1",
  "com.datadog.openfeature.internal.config.SdkVersion",
  "com.datadog.openfeature.internal.delivery.HttpCall",
  "com.datadog.openfeature.internal.delivery.HttpCall.CancellableBodySubscriber",
  "com.datadog.openfeature.internal.exposure.ExposureDeduplicationCache.Sent",
  "com.datadog.openfeature.internal.flagevaluation.FlagEvalEvent",
  "com.datadog.openfeature.internal.flagevaluation.FlagEvaluationPipeline.SerializingHandlerForTest",
  "datadog.trace.api.openfeature.Provider",
)

java {
  toolchain {
    languageVersion = JavaLanguageVersion.of(11)
  }
}

val shaded by configurations.creating {
  isCanBeConsumed = false
  isCanBeResolved = true
}

dependencies {
  api("dev.openfeature:sdk:1.23.0")
  implementation("io.opentelemetry:opentelemetry-api:1.66.0")
  api(libs.jackson.core)

  // Baked into the published jar (see shadedJar below), so they never appear in the POM.
  // :components:function comes with collections, and the class-retention annotations stay
  // compile-only, so they aren't shaded.
  for (module in listOf(":components:collections", ":components:strings")) {
    compileOnly(project(module))
    shaded(project(module))
    testImplementation(project(module))
    "jmhImplementation"(project(module))
  }

  testImplementation(libs.bundles.junit5)
  testImplementation(libs.bundles.mockito)
}

jmh {
  jmhVersion = libs.versions.jmh.get()
}

tasks.withType<JavaCompile>().configureEach {
  configureCompiler(JavaVersion.VERSION_11)
}

tasks.withType<Javadoc>().configureEach {
  javadocTool = javaToolchains.javadocToolFor(java.toolchain)
}

tasks.named<Jar>("jar") {
  destinationDirectory = layout.buildDirectory.dir("libs-unbundled")
  archiveClassifier = "unbundled"
  manifest {
    attributes("Automatic-Module-Name" to "com.datadog.openfeature")
  }
}

// The SDK depends on no agent module: the internal components it uses are relocated into its own
// package, so they never collide with the attached agent's copy, and only the classes the SDK
// reaches are kept. The Shadow plugin is not applied, so the publication and its POM stay those of
// the java component; only the jar it publishes is replaced.
val shadedPrefix = "com.datadog.openfeature.internal.shaded"
val shadedPackages = listOf("datadog.trace.util", "datadog.trace.api.function", "datadog.contract")
// The jar holds only the SDK's own packages: anything else, such as a package a bundled component
// gains later, is unrelocated and would be shared with whatever agent version is attached.
val allowedEntries = listOf("com/datadog/openfeature/", "datadog/trace/api/openfeature/", "META-INF/", "dd-openfeature.version")
// The agent compiles its side of the bridge SPI against the unrelocated classes, and applications
// see the public API: neither may expose a shaded type, as the two sides would not link.
val exportedPackages = Regex("(com/datadog/openfeature|datadog/trace/api/openfeature)/[^/]+\\.class|com/datadog/openfeature/internal/bridge/.+\\.class")
val shadedJar = tasks.register<ShadowJar>("shadedJar") {
  description = "Builds the published jar, with the internal components it uses relocated into it."
  group = "build"
  archiveBaseName = openFeatureArtifactId
  archiveClassifier = ""
  destinationDirectory = layout.buildDirectory.dir("libs")
  from(sourceSets.main.map { it.output })
  configurations.set(listOf(shaded))
  shadedPackages.forEach { relocate(it, "$shadedPrefix.$it") }
  minimize()
  // Minimizing reads the class directories of every source set by default, which would compile
  // the test and JMH sources whenever the SDK jar is packaged (CI packages with -PskipTests).
  sourceSetsClassesDirs.setFrom(sourceSets.main.map { it.output.classesDirs.filter { dir -> dir.isDirectory } })
  manifest {
    // The plain jar's manifest: the Implementation-* attributes and the module name.
    from(tasks.jar.get().manifest)
  }
  duplicatesStrategy = DuplicatesStrategy.FAIL
  // Checked here, so the check is cached with the jar. The check reads this script's filters and
  // functions, which the configuration cache can't serialize.
  notCompatibleWithConfigurationCache("The jar check reads filters and functions from the build script")
  val shadedPath = shadedPrefix.replace('.', '/') + "/"
  // A multi-release jar keeps a class's versioned copy under META-INF/versions/<n>/, which a JVM
  // of that version loads instead: check it as the class it stands for.
  val versioned = Regex("META-INF/versions/[0-9]+/(.+)")
  doLast {
    ZipFile(archiveFile.get().asFile).use { zip ->
      val entries = zip.entries().asSequence().toList()
      val logicalName = { name: String -> versioned.matchEntire(name)?.groupValues?.get(1) ?: name }
      val foreign = entries.map { it.name }.filterNot { entry ->
        val name = logicalName(entry)
        allowedEntries.any { name.startsWith(it) || (name.endsWith("/") && it.startsWith(name)) }
      }
      check(foreign.isEmpty()) { "Entries outside the SDK's packages in ${archiveFile.get().asFile.name}: $foreign" }
      val exposed = entries.filter { exportedPackages.matches(logicalName(it.name)) }.flatMap { entry ->
        exposedTypes(zip.getInputStream(entry).use { it.readBytes() }).filter { it.contains(shadedPath) }
          .map { "${entry.name.removeSuffix(".class")}: $it" }
      }
      check(exposed.isEmpty()) { "Shaded types in the bridge SPI or public API: $exposed" }
    }
  }
}
// Shadow registers this configuration only when shadedJar is realized, so its lock entries would come
// and go between lockfile refreshes. Minimizing ignores the external modules they pin.
configurations.matching { it.name == "shadowMinimizeApi" }.configureEach {
  resolutionStrategy.deactivateDependencyLocking()
}
// The reproducible-build check (jardiff) compares the published jar: the shaded one, not the
// unbundled plain jar it would pick without the Shadow plugin.
tasks.named<JardiffTask>("compareToReferenceJar") {
  candidateJar.set(shadedJar.flatMap { it.archiveFile })
}
listOf("apiElements", "runtimeElements").forEach { name ->
  configurations.named(name) {
    outgoing.artifacts.clear()
    outgoing.artifact(shadedJar)
  }
}
tasks.named("assemble") {
  dependsOn(shadedJar)
}
// CI builds the published jars with `jar` and collects them from build/libs.
tasks.named("jar") {
  finalizedBy(shadedJar)
}

/** The types a class exposes: its supertypes and the signatures of its public and protected members. */
fun exposedTypes(classFile: ByteArray): List<String> {
  val types = mutableListOf<String>()
  val exported = Opcodes.ACC_PUBLIC or Opcodes.ACC_PROTECTED
  ClassReader(classFile).accept(
    object : ClassVisitor(Opcodes.ASM9) {
      override fun visit(version: Int, access: Int, name: String, signature: String?, superName: String?, interfaces: Array<String>?) {
        types += listOfNotNull(signature, superName) + interfaces.orEmpty()
      }

      override fun visitField(access: Int, name: String, descriptor: String, signature: String?, value: Any?): FieldVisitor? {
        if (access and exported != 0) types += listOfNotNull(descriptor, signature)
        return null
      }

      override fun visitMethod(access: Int, name: String, descriptor: String, signature: String?, exceptions: Array<String>?): MethodVisitor? {
        if (access and exported != 0) types += listOfNotNull(descriptor, signature) + exceptions.orEmpty()
        return null
      }
    },
    ClassReader.SKIP_CODE
  )
  return types
}

// The agent bridge SPI versions, with the first SDK release shipping each of them. A released
// version is frozen (only default methods can be added): check it against that release.
val bridgeSpiBaselines = mapOf<String, String?>(
  "v1" to "1.69.0",
)
bridgeSpiBaselines.forEach { (spi, baseline) ->
  if (baseline != null) {
    val baselineSdk = "com.datadoghq:dd-openfeature:$baseline"
    val check = tasks.register<JapicmpTask>("japicmpBridge${spi.uppercase()}") {
      description = "Checks the agent bridge SPI $spi stays compatible with dd-openfeature $baseline."
      oldArchives.from(configurations.detachedConfiguration(dependencies.create("$baselineSdk@jar")))
      oldClasspath.from(configurations.detachedConfiguration(dependencies.create(baselineSdk)))
      newArchives.from(shadedJar)
      newClasspath.from(configurations.named("runtimeClasspath"))
      packageIncludes.add("com.datadog.openfeature.internal.bridge.$spi")
      // The agent implements the SPI: an abstract method added to an interface breaks it.
      failOnModification.set(true)
      failOnSourceIncompatibility.set(true)
      txtOutputFile.set(layout.buildDirectory.file("reports/japicmp/bridge-$spi.txt"))
    }
    tasks.named("check") {
      dependsOn(check)
    }
  }
}

// The public API, outside the internal packages, must stay compatible with the previous release:
// each release keeps the API of all the previous ones. The previous release is the latest one
// before the version being built, so release branches compare against their own line.
val publicApiBaseline = "(,${version.toString().removeSuffix("-SNAPSHOT")})"
val japicmpPublicApi = tasks.register<JapicmpTask>("japicmpPublicApi") {
  description = "Checks the public API stays compatible with the previous dd-openfeature release."
  val baselineSdk = "com.datadoghq:dd-openfeature:$publicApiBaseline"
  oldArchives.from(configurations.detachedConfiguration(dependencies.create("$baselineSdk@jar")))
  oldClasspath.from(configurations.detachedConfiguration(dependencies.create(baselineSdk)))
  newArchives.from(shadedJar)
  newClasspath.from(configurations.named("runtimeClasspath"))
  packageIncludes.addAll("com.datadog.openfeature", "datadog.trace.api.openfeature")
  failOnModification.set(true)
  failOnSourceIncompatibility.set(true)
  txtOutputFile.set(layout.buildDirectory.file("reports/japicmp/public-api.txt"))
}
tasks.named("check") {
  dependsOn(japicmpPublicApi)
}

// The shared FFE fixtures live outside any source set, so Gradle neither copies nor packages them:
// the tests and benchmarks read them from disk, and the smoke tests copy the files they need.
val fixtures = layout.projectDirectory.dir("src/test/fixtures")

tasks.withType<Test>().configureEach {
  inputs.dir(fixtures).withPropertyName("fixtures").withPathSensitivity(PathSensitivity.RELATIVE)
}

// ScaleSuiteTest checks the case files that ScaleSuiteBenchmark lists in its @Param. It reads the
// annotation by reflection, as the test source set cannot compile against the jmh one.
tasks.named<Test>("test") {
  classpath += sourceSets["jmh"].output + configurations["jmhRuntimeClasspath"]
}

// The scale benchmarks read the fixtures from disk at run time, so a fixture change reruns them. A
// file tree rather than a directory: the suites are missing when the submodule is not initialized.
tasks.named("jmh") {
  inputs.files(
    fixtures.dir("ffe-system-test-data").asFileTree.matching { include("evaluation-suites/**") }
  ).withPropertyName("scaleSuites").withPathSensitivity(PathSensitivity.RELATIVE)
}
