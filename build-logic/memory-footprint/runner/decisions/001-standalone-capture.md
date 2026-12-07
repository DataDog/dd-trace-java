# 001. Capture the packaged agent in a standalone workload

Status: accepted for the pilot. [ADR 009](009-gradle-plugin.md) replaces the launcher.

Use Gradle to assemble `:dd-java-agent:shadowJar`. An on-demand source launcher starts that jar
with a measurement agent and an embedded Tomcat/H2 workload. Each selection and repetition has
its own JVM. The same fixture runs without the agent for the baseline.

| Option | Benefits | Costs |
| --- | --- | --- |
| Standalone fixture | Reproduces agent startup, integration activation, and export with a controlled workload and a matched baseline. | Covers one library topology. The tool owns dependency pins and must check activation. |
| Instrumentation and core test suites | Existing fixtures give broad library and API coverage. Assertions can identify representative lifetime boundaries and useful heap roots. | Test runners, fake writers, global fixtures, and test-only instrumentation can change lifecycle or memory. A test passing does not establish a comparable process baseline. |
| Gradle plugin | Could wire agent artifacts and future fixture tasks through providers. | Adds build logic for a tool whose capture runs independently of the build. Resumable measurements still need their own output and protocol. |

Check effective product configuration, Servlet and JDBC applicability after warmup, and receipt
of a real trace export. Use existing tests as a source of workload shapes when adding scenarios.
Each new scenario must supply a matched baseline, evidence of activation, and independent validation.
