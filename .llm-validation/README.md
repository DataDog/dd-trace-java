# Agent instruction validation

The [LLM Validation Platform](https://github.com/ddoghq/llm-validation-platform) checks whether
repository guidance improves agent answers. Both CI jobs are advisory and do not block merging.

## Changing agent guidance

When you add, edit, move, or remove agent guidance, add or update a matching
[eval case](suites/java-agent-instructions.yaml) in the same PR. This applies to root and scoped
`AGENTS.md` and `CLAUDE.md`, skills and their references, and subagent definitions.

1. Write a realistic task that exercises the guidance. Check the expected answers and common
   mistakes against the repository.
2. For root `AGENTS.md` or `.claude/CLAUDE.md`, list the changed root file in the case's `files:` and
   add the case ID to the `minimum` preset in [config.yaml](config.yaml). For scoped guidance,
   skills, or subagents, use `comparisons: [setup]` and list the relevant guidance in `files:`.
   Check that the `setup` inventory covers new or moved guidance and its resources.
3. Run the affected case live before requesting review. Use the PR job if it ran your case, or run
   the case locally. Use a focused setup run for scoped guidance, skills, and subagents.
4. Review the answers and include the case ID, tested commit, and report or CI job link in the PR.
   If the live run is incomplete, say what is pending.

### Run a case locally

Use a Java checkout at the commit under review. Setup evals read guidance tracked at `HEAD`.

Docker bundles .NET and Claude Code. Follow the platform's
[local runner guide](https://github.com/ddoghq/llm-validation-platform/blob/v0.1.6/README.md#run-locally)
for the image and live gateway access. Pass `--case <id> --require-complete` to run one case. For a
setup eval, use `--comparison setup` without `--base-sha`.

The commands below use the .NET SDK on your machine. The runner targets .NET 8. Run from the
platform checkout and set `java_checkout` to the absolute path of your Java checkout and `case_id`
to the case ID.

```bash
output_dir=$(mktemp -d)

# For root instruction changes
dotnet run --project src/Datadog.LlmValidation.Cli -- run \
  --repo "$java_checkout" --base-sha origin/master --case "$case_id" --require-complete \
  --report "$output_dir/report.md" --out "$output_dir/results.json" \
  --details "$output_dir/details.json"

# For scope-specific instructions, skills, and subagents
dotnet run --project src/Datadog.LlmValidation.Cli -- run \
  --repo "$java_checkout" --comparison setup --case "$case_id" --require-complete \
  --report "$output_dir/setup-report.md" --out "$output_dir/setup-results.json" \
  --details "$output_dir/setup-details.json"
```

Use `--dry-run` in setup mode to check case selection and the file inventory, or `--fake` for an
offline smoke check. Use a live run to check agent behavior.

## PR checks

`llm validation` compares answers before and after changes to `AGENTS.md` and `.claude/CLAUDE.md`.
It skips `master` and skips answer evaluation when those files are unchanged. It also reports
instruction size, including relative imports, in bytes rather than runtime tokens.

When reviewing guidance, check correctness, duplication, and whether detailed procedures belong
in a skill or scoped documentation. Read the answers alongside the scores; a PASS does not prove
every instruction is useful.

## Scheduled setup evaluation

The [DDCI schedule](https://github.com/ddoghq/dd-source/blob/main/domains/devex/ci/apps/changeorchestrator/internal/scheduled/configs/prod/apm-java/dd-trace-java-agent-setup-eval.yaml)
runs `llm validation (setup smoke)` on `master` every Monday at 15:00 UTC. It sets
`LLMVAL_SETUP_ENABLED=true` and `LLMVAL_SETUP_PRESET=setup-full`. The job compares the declared
repository setup with minimal guidance at the same commit and runs every setup-eligible case three times.

Setup artifacts are retained for 13 months. A result applies to the evaluated commit and tasks,
not to every individual skill.

The initial cases use read-only answers and fixtures. They do not measure full implementation
workflows, multi-agent reviews, external MCPs/plugins, or alternative model/effort settings.

## Where to find results

Open the CI job's artifacts:

| Check | Report | Answers and judgments |
|---|---|---|
| PR instructions | `report.md` | `details.json` |
| Scheduled setup | `setup-report.md` | `setup-details.json` |
| Instruction size | `build/llm-validation/context-growth.md` | — |

## Maintaining the checks

- `instruction_files` in [config.yaml](config.yaml) controls PR comparisons. The `setup` inventory
  lists guidance removed from the minimal variant. `setup-full` picks up setup-eligible cases automatically.
- Keep both platform references in `.gitlab-ci.yml` in sync when upgrading.
- When editing a standalone guidance file, add this reminder below its content if it has none.
  Import-only files and symlink aliases already point to the source guidance.

  ```html
  <!-- Changing this guidance? Add or update and run the matching eval. See .llm-validation/README.md. -->
  ```

For CI troubleshooting, see the [platform CI guide](https://github.com/ddoghq/llm-validation-platform/blob/v0.1.6/ci/README.md).
