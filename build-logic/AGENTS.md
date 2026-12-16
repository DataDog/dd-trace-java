# Working in build-logic

Use `gradle-best-practices` before changing Gradle code here. If it is missing or incomplete,
follow the [skill setup](../docs/how_to_work_with_gradle.md#gradle-skills) before editing.

This included build holds project conventions, the smoke-test, tag-registry and
testcontainers plugins, and the config group annotation processor (`config-processor`). Its
settings import `../gradle/libs.versions.toml` and configure repository proxies separately from
the main build.

The smoke-test plugin runs nested builds with older Gradle versions. Its tests use Java 21
for that reason; keep that launcher when changing the tests or toolchain configuration.

## Config group processor

The `dd-trace-java.config-groups` convention adds `config-processor` to the annotation
processor path of main-build modules, which reach it through the top-level `includeBuild`.
javac loads it in the JDK of each compile task, so its main code targets `release = 8`: no
Java 9+ APIs or syntax. It cannot depend on main-build projects, so it names the
`components/config` types it reads and generates code for as strings (`Names`).

Its tests compile groups in-process against those types, which javac reads from the component
source directories that the test task passes. `ValueRulesTest` checks the parsing rules the
processor copies (`ValueRules`) against the component's `ValueParsing`. The main-build modules
with config groups, such as `:components:config` (test sample groups) and `:internal-api`, check
the generated code end to end.

## Tests

The plugin tests use JUnit 5 and Kotlin. Reuse the module's TestKit setup, including its
repository proxy handling and environment isolation.

Run the tests for the module you changed, for example:

```shell
./gradlew -p build-logic :smoke-test-app:test
```

For changes across modules, `./gradlew :build-logic:check` runs the included build's checks
from the repository root. Run `./gradlew -p build-logic spotlessApply` for formatting.
