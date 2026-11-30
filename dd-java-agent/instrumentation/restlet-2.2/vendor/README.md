# Vendored Restlet JSE

The Maven directory contains the two Restlet JSE core JARs used by this module.

- `2.2.0` is used for compilation and baseline tests. [OSGeo release repository](https://repo.osgeo.org/repository/release/org/restlet/jse/)
- `2.4.4` is used for `latestDepTest`.

Muzzle checks both pinned versions. Both JARs have no transitive Maven dependencies,
so Gradle resolves them directly from the local repository.

Run `shasum -a 256 -c SHA256SUMS` from this directory to verify the JARs.

Restlet is redistributed here under the Apache License 2.0.
The copyright notices come from the upstream release sources.
[License](LICENSE) · [Notices](NOTICE)

When updating a version, replace its JAR, update the version in `build.gradle` and its entry in
`SHA256SUMS`, and regenerate `gradle.lockfile`. Run the module's `test`, `latestDepTest`,
and `muzzle` tasks.
