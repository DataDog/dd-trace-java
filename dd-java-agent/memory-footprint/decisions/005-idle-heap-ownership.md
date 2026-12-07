# 005. Reconcile idle heap by object identity

Status: accepted.

Capture a live heap dump before graph traversal and a second dump with the objects in the bounded
graph marked by identity. Remove the diagnostic marker array and split the remaining dump objects
into the marked and unmarked cohorts. Compare both cohorts against the matching no-agent dump.
Record reflection objects and the arrays and strings they reference. Classify other generic
containers by nearby named referrers where the evidence supports an owner. Nearby references tell
us what uses an object. They do not prove exclusive retention.

| Option | Benefits | Costs |
| --- | --- | --- |
| Marked dumps plus a before-probe control | Measures observation overhead and removes graph overlap by exact identity within each dump. | Requires diagnostic runs and a HotSpot dump parser. The parser approximates class-mirror shallow sizes. |
| Compare class histogram totals | Quick and compact. | Class names alone cannot determine overlap or tell which structure owns an array. |
| Expand traversal from every JVM root | Approaches total measured heap. | Includes fixture and JDK state already present in the baseline. This happened when traversal reached fixture archive indexes. |

Use uncached field enumeration for agent classes. Extend the graph with existing reflection
caches of agent classes, dormant agent class mirrors and defined fields of agent classloaders.
Permit archive backing data for the exact JAR opened by the agent classloader. The existing
identity union ensures shared objects only contribute once. Keep the remaining heap difference
as a diagnostic residual.
