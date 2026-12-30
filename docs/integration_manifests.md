# Integration Manifests

An integration manifest (`<name>.manifest.yaml`) is a small YAML file stored next to an integration's source code.
It describes what Datadog instruments, so that tools can list the supported integrations without parsing Java code.
Manifests are metadata only: the agent does not load them.

For example, [`jedis.manifest.yaml`](../dd-java-agent/instrumentation/jedis/jedis.manifest.yaml):

```yaml
_v: 1
name: jedis
display_name: Jedis
description: Instruments Jedis commands to Redis, creating client spans for cache and key-value operations.
packages:
- name: redis.clients:jedis
category:
- db.client
systems:
- redis
creation_date: '2018-02-05'
```

## Schema

The public [Integration Manifest v1 JSON Schema][schema] is the source of truth for the format and the allowed values.
It is shared by all Datadog tracing libraries. Fetch the current version before you write or change a manifest, whether
you work by hand or with a coding agent:

```shell
curl -sSfL -o /tmp/manifest.schema.json \
  https://raw.githubusercontent.com/DataDog/schema/main/integration-manifest/v1/manifest.schema.json
```

All eight fields are required, and unknown fields are rejected. Keep them in this order:

| Field | What to write in this repository |
|---|---|
| `_v` | Always `1`. |
| `name` | The instrumentation name that identifies the integration. See [Name and location](#name-and-location). |
| `display_name` | The established name of the library or product, with its own spelling and capitalization, such as `OkHttp` or `gRPC`. |
| `description` | One sentence, usually starting with "Instruments", about what Datadog instruments rather than what the library does. Avoid lists of methods and version numbers. |
| `packages` | Maven coordinates (`group:artifact`, no version) of the artifacts that contain the instrumented classes, usually those in the muzzle `pass` directives. List each supported Scala build separately. Use `[]` for JDK classes and for products without a public Maven artifact. |
| `category` | The kinds of operations instrumented, from the schema's `category` enum. Use `other`, on its own, only when no listed category applies. |
| `systems` | The specific systems the integration is bound to, from the schema's `systems` enum. Use `[]` when there are none, or when the backend is chosen at runtime, as with JDBC. |
| `creation_date` | Quoted `'YYYY-MM-DD'` author date of the first commit with working instrumentation, not the date the manifest is written. |

Sort `packages`, `category`, and `systems` alphabetically. The order has no meaning.

To choose `category` and `systems`, read the schema's `x-category-applicability`, `x-category-definitions`,
`x-system-applicability`, and `x-system-definitions` annotations, and apply them to what the instrumentation code does.
Package names, span tags, and underlying transports are not enough on their own. Security checks and Data Streams
Monitoring checkpoints can be mentioned in `description`, but do not add a category or system by themselves.

Never invent a value. If an integration needs one that the schema lacks, see [Proposing a value][propose-value].

## Name and location

Write one manifest per integration, covering all its modules: every supported library version and product feature,
including those disabled by default. Modules that only serve security, profiling, or the agent itself usually have no
manifest.

- **Name**: a name that the modules pass to `super(...)`, usually the first. Skip names shared by unrelated libraries:
  JUnit 5 modules call `super("ci-visibility", "junit-5", ...)`, so their manifest is named `junit-5`.
- **File name**: `<name>.manifest.yaml`, matching the `name` field exactly.
- **Location**: the integration's module directory, or the framework directory when several modules share the manifest,
  as in `dd-java-agent/instrumentation/jedis/jedis.manifest.yaml`. Look for an existing manifest before adding one.

## Add a manifest

1. Fetch the [schema](#schema).
2. Read all the integration's modules, including their advice, decorators, and muzzle directives.
3. Find `creation_date` in the Git history of the oldest instrumentation class. This needs a full clone:

   ```shell
   git --no-pager log --follow --name-status --diff-filter=ACR --date=short --format='%h %ad %s' -- <path/to/Instrumentation.java>
   ```

   Follow renames, moves, and rewrites back to the first working instrumentation. Stop where the file was copied (`C`)
   from a different integration, because older commits belong to that one.
4. Write the manifest, then [validate it](#validate-a-manifest).

## Validate a manifest

No build task or CI job in this repository checks manifests, so validate every manifest you add or change against the
public schema. Any JSON Schema draft-07 validator works, for example
[check-jsonschema](https://github.com/python-jsonschema/check-jsonschema), which you can also run without installing it as
`uvx check-jsonschema`:

```shell
check-jsonschema \
  --schemafile https://raw.githubusercontent.com/DataDog/schema/main/integration-manifest/v1/manifest.schema.json \
  dd-java-agent/instrumentation/jedis/jedis.manifest.yaml
```

The schema cannot check accuracy. Also confirm that every value matches the current code, that the name, file name, and
list order follow this guide, and that `creation_date` comes from Git history and is not in the future.

## Maintain a manifest

Update the manifest in the same pull request when a change:

- adds or removes an instrumented artifact (`packages`)
- starts or stops instrumenting a kind of operation (`category`)
- adds or drops dedicated support for a system (`systems`)
- makes the `description` inaccurate
- renames or moves the integration (`name`, `display_name`, file name, and location)

Bug fixes, refactorings, new tags, and new versions of a listed artifact usually need no manifest change.
Change `creation_date` only to correct it. When you remove an integration, delete its manifest too.

[schema]: https://github.com/DataDog/schema/blob/main/integration-manifest/v1/manifest.schema.json
[propose-value]: https://github.com/DataDog/schema/blob/main/integration-manifest/README.md#proposing-a-value
