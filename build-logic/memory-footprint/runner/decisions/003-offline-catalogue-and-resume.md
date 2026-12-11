# 003. Keep capture, catalogue and calculator independent

Status: accepted for the pilot.

Store each completed repetition as an atomically published JSON file. Freeze and hash the agent,
runner, probe and fixture dependencies. Resume under a run-directory lock with the frozen runner
and the original JDK. Keep the validation formula, aliases, coverage and annotations in the JSON
catalogue. The calculator opens the file locally and computes each selected phase in the browser.

| Option | Benefits | Costs |
| --- | --- | --- |
| Versioned JSON and local page | The same artifact works in the browser, tests, and command-line tools. A finished capture can be reused offline and shared independently of the agent jar. | Comments live in data fields. The browser needs the user to select a local file. |
| JSONC or TOML | Supports editorial comments alongside values. | Adds a parser to the local page, or a conversion step. |
| Live capture service | UI could submit capture requests and show progress. | Requires a server, JVM sandboxing, contention handling and a deployment. |

Exercise interruption after a completed repetition and compare the file hash before and after
resuming. Load the generated catalogue in the browser and compare its full-selection result with
the runner's holdout prediction. Display failed validation and any unsupported input directly.
