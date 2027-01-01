# Bits Code environment

The setup and update scripts live in this directory so their dependencies can be
reviewed alongside repository changes. Configure their entry points, variables,
secrets and network policy through [Bits Code environment settings](https://docs.datadoghq.com/bits_ai/bits_code/setup/#environment-setup).

## Script entry points

In the dd-trace-java repository environment, configure:

| UI tab | Command |
| --- | --- |
| Setup Script | `bash tooling/bits-code/setup.sh` |
| Update Script | `bash tooling/bits-code/update.sh` |

Run both commands from the repository checkout root. Keep the entry-point paths
stable and validate which revision each hook sees before changing the UI calls.

Setup installs missing build tools (`bc`, `time`, `netcat-openbsd`, and base
compilers) and JDK 21 or newer, initializes the
`dd-openfeature/src/test/fixtures/ffe-system-test-data` submodule with full
history when registered on the checked-out branch, configures Gradle proxies
idempotently, runs `DDSpanIdTest` (required, up to two attempts) and a
best-effort `:dd-trace-api:spotlessCheck` cache warm-up (up to two attempts),
and records the revision. Setup and update intentionally skip
`dd-java-agent/agent-jmxfetch/integrations-core` because Bits Code sandboxes do
not allowlist that repository; as a result, `agent-jmxfetch`'s
`copyMetricConfigs` packages an empty `metricconfigs.txt` in sandboxes, so
JMXFetch tests that require bundled integration configs will not pass there
(outside Bits Code, GitLab CI initializes submodules via
`GIT_SUBMODULE_STRATEGY: normal` and local builds use standard git submodule
checkout). Update uses the revision marker, falling back to `origin/master`, to
decide whether to refresh `ffe-system-test-data` and warm Gradle (with up to two
attempts). It also restores a dirty submodule working tree when the checkout
differs from the gitlink, unshallows before updating when needed, and refreshes
changed proxy init-script contents.

The scripts use `dd-trace-java-proxy-repositories.init.gradle.kts` in Gradle's
`init.d` directory and `.dd-trace-java-bits-snapshot-sha` in the Gradle user home.

## Repository changes that affect this environment

Review setup and update when a change affects:

- Required JDK versions, OS packages, native tools or container tooling.
- Gradle wrappers, build plugins, module build files, lockfiles or task options.
- The focused test's task, class name or runtime requirements.
- Repository paths, resources, submodules or their initialization requirements.
- Dependency repositories, proxy configuration, credentials or network domains.
- Files and conditions used to decide whether an existing snapshot needs refresh.

Update affected script references and the requirements below in the same PR.
For external settings changes, include the required UI update in the PR's
activation instructions. A repository commit does not update those settings.

## Variables and secrets

Use the repository environment's **Variables & Secrets** tab. The current configuration uses these environment variables (including the four Gradle proxy variables):

| Name | Used by |
| --- | --- |
| `DD_JAVA_VERSION` | Base sandbox JDK selection (keep `21`; Gradle Foojay resolves other toolchains on demand) |
| `MAVEN_REPOSITORY_PROXY` | Setup's Maven proxy configuration |
| `GRADLE_PLUGIN_PROXY` | Setup's Gradle plugin proxy configuration |
| `ORG_GRADLE_PROJECT_mavenRepositoryProxy` | Gradle during setup and agent execution |
| `ORG_GRADLE_PROJECT_gradlePluginProxy` | Gradle during setup and agent execution |
| `TESTCONTAINERS_HUB_IMAGE_NAME_PREFIX` | Optional Docker Hub mirror prefix for Testcontainers images |
| `TESTCONTAINERS_RYUK_DISABLED` | Set to `true` when running Testcontainers under rootless Podman |

Keep each Gradle property value aligned with its corresponding setup variable.
The live internal proxy URLs are deployment settings, not repository defaults.
The UI entries provide the Gradle properties to later commands without relying
on exports from the setup process.

Setup also reads `HTTPS_PROXY` (or `https_proxy`) for JVM proxy properties and
warns if it is absent. `GRADLE_USER_HOME` is optional and defaults to
`$HOME/.gradle`; `HOME` is supplied by the sandbox.

Environment variables are available during setup and agent execution. Secrets
are available during setup only; see the [environment configuration guide](https://docs.datadoghq.com/bits_ai/bits_code/setup/#configure-repository-environment).
Keep secret values in settings and document required names and consumers here
when adding a credential requirement.

To change variables or secrets:

1. Update the documented requirements and affected scripts in the PR.
2. Have the environment maintainer apply the corresponding change in Bits Code
   repository settings, preserving unrelated and inherited entries.
3. Run setup verification and a subsequent agent build to check both phases.

These are UI configuration steps. This directory does not synchronize variable,
secret or policy changes to Bits Code automatically.

## Internet access

Preserve **Custom + Organization default** during the script migration. The
current custom domains, in addition to inherited defaults, are:

```text
api.foojay.io
api.github.com
archive.eclipse.org
archive.ubuntu.com
codeload.github.com
download.eclipse.org
github.com
groovy.jfrog.io
packages.confluent.io
plugins.gradle.org
public.dhe.ibm.com
release-assets.githubusercontent.com
services.gradle.org
storage.googleapis.com
```

This records the existing configuration; it is not a minimal or exhaustive
dependency-domain list. Review it when dependencies or download sources change.

The [Bits Code setup guide](https://docs.datadoghq.com/bits_ai/bits_code/setup/#configure-repository-environment)
documents network access during setup. The configured internet-access policy
controls outbound access during agent execution.

## Activation and validation

1. Make the scripts available on the revision used to build the snapshot.
2. Before switching the UI, test the hook checkout behavior on a branch that
   contains this migration and an existing branch that predates it. Confirm
   which revision supplies each script and whether both hooks can find it.
   If a hook uses the selected revision, older branches must include this
   migration before using the new entry point. Keep the previous UI
   configuration until the supported-branch requirement is established.
3. Save the existing UI scripts for rollback, then set the two entry-point
   commands above. Preserve variables, secrets and network policy.
4. Run setup in a fresh Bits Code environment. Verify required tools, real
   focused-test success, proxy init contents and the revision marker.
5. Restore a warm sandbox on the selected branch and run update. Check expected
   refreshes and preserved caches, then run the focused test again.
6. For changes to requirements, repeat the affected build or tool invocation
   during agent execution to verify its variables and network access.

Record the tested revision and the outcomes of the fresh and restored sandbox
runs. Check the expected tool, test and refresh results, including warnings,
rather than relying only on the hook's exit status.
