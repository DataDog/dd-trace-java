# Conventions

## CI builder image inputs

The `dd-trace-java.ci-builder-inputs` convention tracks the CI builder image identity
in Gradle build cache keys. It is enabled only in CI (`CI=true`).
It reads the `ciBuilderImage` Gradle property and adds
`ciBuilderIdentity` inputs to `Test`, `Exec` and `JavaExec` tasks in projects that apply it.

> [!NOTE]
> The property is an opaque identity. It can hold the current builder repository
> and version prefix, such as `registry.example/builder:ci-`, or a future content
> hash. Moving a tag to different contents without changing the property does not
> invalidate cached results.

For other tasks, declare the input explicitly. The provider returns an empty map locally:

```Gradle Kotlin DSL
plugins {
  id("dd-trace-java.ci-builder-inputs")
}

tasks.named("generateNativeLibrary") {
  inputs.property("ciBuilderIdentity", ciBuilderInputs.identity)
}
```

## Config groups

The `dd-trace-java.config-groups` convention generates the config groups of a module
(see `components/config`). It adds the `config-processor` annotation processor of this build
to the `main` source set and passes it the declaration file,
`metadata/supported-configurations.json` by default. The file is an input of the compile tasks,
tracked by content only.

```Gradle Kotlin DSL
plugins {
  id("dd-trace-java.config-groups")
}

configGroups {
  // Optional: another declaration file, and the groups of another source set
  declarations = file("src/test/declarations/supported-configurations.json")
  sourceSet(sourceSets.test)
}
```
