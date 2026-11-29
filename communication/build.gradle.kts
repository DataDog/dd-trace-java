plugins {
  `java-library`
  id("dd-trace-java.module.internal-library")
  id("dd-trace-java.conventions.testing.groovy")
}

description = "communication"

dependencies {
  implementation(libs.slf4j)

  api(project(":remote-config:remote-config-api"))
  implementation(project(":remote-config:remote-config-core"))
  implementation(project(":internal-api"))
  implementation(project(":utils:container-utils"))
  implementation(project(":utils:filesystem-utils"))
  implementation(project(":utils:socket-utils"))
  implementation(project(":utils:version-utils"))

  api(libs.datadog.okio)
  api(libs.datadog.okhttp)
  api(libs.moshi)
  // metrics-lib is needed rather than metrics-api to change the default port of StatsD connection manager
  // TODO Could help decoupling it later to only depend on metrics-api
  implementation(project(":products:metrics:metrics-lib"))

  testImplementation(project(":utils:test-utils"))
  testImplementation(libs.bundles.junit5)
  testImplementation(libs.bytebuddy)
  testImplementation("org.msgpack:msgpack-core:0.8.20")
  testImplementation("org.msgpack:jackson-dataformat-msgpack:0.8.20")
  testImplementation(libs.okhttp3.mockwebserver)
}

tasks.named<Test>("forkedTest") {
  // Under JNI checks, native calls work on copies of Java arrays, which exposes code that hands a
  // native call the same array as input and output. GzippedRequestBodyForkedTest relies on it.
  jvmArgs("-Xcheck:jni")
}

extra["minimumBranchCoverage"] = 0.5
extra["minimumInstructionCoverage"] = 0.8
extra["excludedClassesCoverage"] = listOf(
  "okhttp3.internal.PatchUtil",
  "okhttp3.internal.PatchUtil.1",
  "okhttp3.internal.PatchUtil.2",
  "okhttp3.internal.platform.PatchPlatform",
  "datadog.communication.ddagent.ExternalAgentLauncher",
  "datadog.communication.ddagent.NoopFeaturesDiscovery",
  "datadog.communication.ddagent.ExternalAgentLauncher.NamedPipeHealthCheck",
  "datadog.communication.ddagent.SharedCommunicationObjects.FixedConfigUrlSupplier",
  "datadog.communication.ddagent.SharedCommunicationObjects.RetryConfigUrlSupplier",
  "datadog.communication.http.OkHttpUtils",
  "datadog.communication.http.OkHttpUtils.1",
  "datadog.communication.http.OkHttpUtils.ByteBufferRequestBody",
  "datadog.communication.http.OkHttpUtils.CopyingSink",
  "datadog.communication.http.OkHttpUtils.CustomListener",
  "datadog.communication.http.OkHttpUtils.GZipRequestBodyDecorator",
  "datadog.communication.http.OkHttpUtils.GzipStream",
  "datadog.communication.http.OkHttpUtils.JsonRequestBody",
  "datadog.communication.BackendApiFactory",
  "datadog.communication.BackendApiFactory.Intake",
  "datadog.communication.EvpProxyApi",
  "datadog.communication.IntakeApi",
  "datadog.communication.util.IOUtils",
  "datadog.communication.util.IOUtils.1",
  "datadog.communication.http.SocketUtils",
)
extra["excludedClassesBranchCoverage"] = listOf(
  "datadog.communication.ddagent.TracerVersion",
  "datadog.communication.BackendApiFactory",
  "datadog.communication.EvpProxyApi",
  "datadog.communication.IntakeApi",
)
extra["excludedClassesInstructionCoverage"] = listOf(
  // can't reach the error condition now
  "datadog.communication.fleet.FleetServiceImpl",
  "datadog.communication.ddagent.SharedCommunicationObjects",
  "datadog.communication.ddagent.TracerVersion",
  "datadog.communication.BackendApiFactory",
  "datadog.communication.BackendApiFactory.Intake",
  "datadog.communication.EvpProxyApi",
  "datadog.communication.IntakeApi",
  "datadog.communication.util.IOUtils",
  "datadog.communication.util.IOUtils.1",
)
