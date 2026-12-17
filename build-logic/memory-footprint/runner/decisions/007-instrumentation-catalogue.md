# 007. Configure instrumentation independently of capture fixtures

Status: accepted.

Generate the inventory from the packaged agent in an isolated JVM. Preserve the stock
enablement of the modules behind each flag and the aliases the agent recognises. A module
can become applicable when application classes load. A measured feature can require
several flags, such as Spring MVC with Servlet tracing.

Use the joint capture as the reference for each phase and metric. Count its infrastructure
once and add the terms whose full flag requirements are selected. List the enabled flags
outside that projection alongside the known subtotal. Standalone captures remain available
as evidence for specific fixture and feature combinations.

| Option | Benefit | Cost |
| --- | --- | --- |
| Inventory and shared reference | One configuration view and comparable estimates across supported selections. | New combinations require evidence against the same reference. |
| One estimate per fixture | Preserves independently calibrated totals. | Reading across fixtures requires knowing which shared costs and settings overlap. |
| Combine measurements from module tests | Broad access to existing scenarios. | Test tracers and writers change the graph, and shared services are measured repeatedly. |

Use dedicated fixture JARs from instrumentation projects. Gradle assembles them with the
production agent and provides the local catalogue task. The capture protocol hashes and
freezes its inputs, runs separately from inventory extraction, and publishes completed
repetitions atomically. Module tests still check instrumentation behaviour and provide
application operations and library versions for the fixture authors.
