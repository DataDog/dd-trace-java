# What Does This Do

<!--
The intent of the change, what it achieves or which behavior changes. Describe the outcome, not the implementation.
-->

# Motivation

<!--
Why this change is needed: the product or business rationale, like the customer problem, the incident, the feature request or the cost it addresses.
-->

# Additional Notes

<!--
The design decisions worth a reviewer's attention: the approach picked, the alternatives considered and why they were not picked, and known trade-offs or limitations.

Changing agent guidance? [Add and run a matching eval](https://github.com/DataDog/dd-trace-java/blob/master/.llm-validation/README.md#changing-agent-guidance).
-->

# Contributor Checklist

- Format the title according to [the contribution guidelines](https://github.com/DataDog/dd-trace-java/blob/master/CONTRIBUTING.md#title-format)
- Assign the `type:` and (`comp:` or `inst:`) labels in addition to [any other useful labels](https://github.com/DataDog/dd-trace-java/blob/master/CONTRIBUTING.md#labels)
- Avoid using `close`, `fix`, or [any linking keywords](https://docs.github.com/en/issues/tracking-your-work-with-issues/linking-a-pull-request-to-an-issue#linking-a-pull-request-to-an-issue-using-a-keyword) when referencing an issue  
  Use `solves` instead, and assign the PR [milestone](https://github.com/DataDog/dd-trace-java/milestones) to the issue
- Update the [CODEOWNERS](https://github.com/DataDog/dd-trace-java/blob/master/.github/CODEOWNERS) file on source file addition, migration, or deletion
- Update [public documentation](https://docs.datadoghq.com/tracing/trace_collection/library_config/java/) with any new configuration flags or behaviors
- Once approved and required checks pass, [squash and merge the PR](https://github.com/DataDog/dd-trace-java/blob/master/CONTRIBUTING.md#merging-pull-requests)

Jira ticket: [PROJ-IDENT]

<!--
# Opening vs Drafting a PR:
When opening a pull request, please open it as a draft to not auto assign reviewers before you feel the pull request is in a reviewable state.

# Linking a JIRA ticket:
Please link your JIRA ticket by adding its identifier between brackets (ex [PROJ-IDENT]) in the PR description, not the title.
This requirement only applies to Datadog employees.
-->
