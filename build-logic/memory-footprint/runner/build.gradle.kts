plugins {
  java
  alias(libs.plugins.spotless)
}

group = "com.datadoghq"

dependencyLocking {
  lockAllConfigurations()
  lockMode = LockMode.LENIENT
}

java {
  toolchain.languageVersion.set(JavaLanguageVersion.of(17))
}

spotless {
  java {
    toggleOffOn()
    target("src/**/*.java")
    removeUnusedImports()
    forbidWildcardImports()
    googleJavaFormat()
    tableTestFormatter(libs.versions.tabletest.formatter.get())
  }
}

val heapAnalysis = sourceSets.create("heapAnalysis")

java.registerFeature("heapAnalysis") {
  usingSourceSet(heapAnalysis)
}

dependencies {
  implementation("org.openjdk.jol:jol-core:0.17")
  implementation("com.google.code.gson:gson:2.10")
  implementation("org.apache.tomcat.embed:tomcat-embed-core:9.0.122")
  runtimeOnly("org.apache.tomcat:tomcat-annotations-api:9.0.122")
  implementation("com.h2database:h2:2.4.240")
  implementation("org.springframework:spring-webmvc:5.3.39")
  implementation("org.apache.kafka:kafka-clients:3.8.1")
  runtimeOnly("org.apache.kafka:kafka_2.13:3.8.1")
  implementation("software.amazon.awssdk:sqs:2.25.40")
  implementation("software.amazon.awssdk:s3:2.25.40")
  implementation("software.amazon.awssdk:url-connection-client:2.25.40")
  runtimeOnly("org.slf4j:slf4j-simple:1.7.36")

  add(heapAnalysis.implementationConfigurationName, "com.google.code.gson:gson:2.10")
  add(heapAnalysis.implementationConfigurationName, "org.graalvm.visualvm.modules:org-graalvm-visualvm-lib-jfluid-heap:2.2")

  testImplementation(libs.junit.jupiter)
  testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
  useJUnitPlatform()
}
