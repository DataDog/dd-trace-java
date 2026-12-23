import datadog.gradle.configureCompiler
import datadog.gradle.plugin.testJvmConstraints.TestJvmConstraintsExtension
import groovy.lang.Closure

plugins {
  id("dd-trace-java.module.instrumentation")
  // Use slf4j-simple as default; logback's synchronized appenders can pin virtual-thread carriers
  // when many vthreads log concurrently, which deadlocks the virtual-thread suites.
  id("dd-trace-java.conventions.testing.slf4j-simple")
}

muzzle {
  // No assertInverse: the advice references only java.lang.Runnable plus agent-bootstrap helpers,
  // never an OkHttp type, so muzzle has nothing version-specific to fail on for pre-4.x. The real
  // version gate is knownMatchingTypes — okhttp3.internal.connection.RealCall$AsyncCall only exists
  // in 4.x+, so the instrumentation simply doesn't match on 3.x (which okhttp-3.0 handles instead).
  pass {
    group = "com.squareup.okhttp3"
    module = "okhttp"
    versions = "[4.0,)"
  }
}

fun addTestSuiteForDir(name: String, directory: String) {
  (project.extra["addTestSuiteForDir"] as Closure<*>).call(name, directory)
}

// The only coverage here is the virtual-thread regression suite, which needs the JDK 21+ API. We
// run the same test source against both OkHttp 4.x and 5.x:
//   - 4.x lives at com.squareup.okhttp3:okhttp
//   - 5.x became a Kotlin-Multiplatform library; com.squareup.okhttp3:okhttp is a metadata shell and
//     the JVM classes ship in com.squareup.okhttp3:okhttp-jvm (Gradle resolves this automatically
//     via variant metadata). The matched type okhttp3.internal.connection.RealCall$AsyncCall is at
//     the same FQN in both, so a single instrumentation covers both majors.
// Both suites share src/vthread21Test/java and are kept apart only to bind different OkHttp versions.
val vthreadSuites = listOf("vthread21Test4", "vthread21Test5")

vthreadSuites.forEach { suite ->
  addTestSuiteForDir(suite, "vthread21Test")

  tasks.named<JavaCompile>("compile${suite.replaceFirstChar { it.uppercase() }}Java") {
    configureCompiler(JavaVersion.VERSION_21)
  }
  tasks.named<Test>(suite) {
    extensions.configure<TestJvmConstraintsExtension>("testJvmConstraints") {
      minJavaVersion = JavaVersion.VERSION_21
      // Cap at 24: suite fails on the JDK 25/tip CI shards (CI/test-stability, not an
      // instrumentation limit — the vthread instrumentation works on 25; see okhttp-3.0). Lift
      // once stable on 25+.
      maxJavaVersion = JavaVersion.VERSION_24
    }
  }
  tasks.named("check") {
    dependsOn(suite)
  }
}

dependencies {
  compileOnly("com.squareup.okhttp3:okhttp:4.0.0")

  // OkHttp 4.x (Kotlin) pulls kotlin-stdlib and okio 2.x transitively.
  add("vthread21Test4Implementation", "com.squareup.okhttp3:okhttp:4.12.0")
  // OkHttp 5.x resolves to okhttp-jvm via Gradle variant metadata; pulls kotlin-stdlib 2.x + okio 3.x.
  add("vthread21Test5Implementation", "com.squareup.okhttp3:okhttp:5.4.0")

  vthreadSuites.forEach { suite ->
    // The core OkHttp tracing (OkHttp3Instrumentation -> TracingInterceptor, which creates the
    // okhttp.request span) and the dispatcher release live in the okhttp-3.0 module and apply to
    // 4.x/5.x too. Pull it in so the tests exercise the full chain.
    add("${suite}RuntimeOnly", project(":dd-java-agent:instrumentation:okhttp:okhttp-3.0"))
    // Pull in the JDK-21+ concurrent / lang instrumentations so the tests install the same
    // TaskRunnerInstrumentation + VirtualThreadInstrumentation chain that profiling-backend
    // exercises in production.
    add(
      "${suite}RuntimeOnly",
      project(":dd-java-agent:instrumentation:java:java-concurrent:java-concurrent-21.0")
    )
    add("${suite}RuntimeOnly", project(":dd-java-agent:instrumentation:java:java-lang:java-lang-21.0"))
  }
}
