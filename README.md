# Java debugging agent (demo)

[![CI](https://github.com/Adit12T/java-debugging-agent-demo/actions/workflows/ci.yml/badge.svg)](https://github.com/Adit12T/java-debugging-agent-demo/actions/workflows/ci.yml)
[![License: Apache-2.0](https://img.shields.io/badge/license-Apache--2.0-blue.svg)](LICENSE)

Takes a Java error from Kibana-style logs to the exact class and line, explains the root cause,
writes a regression test that **fails on the bug and passes after the fix**, confirms the failure is reproducible,
and then checks post-fix logs to confirm the error is gone.

## Results

Measured by [ai-eval](https://github.com/Adit12T/ai-eval) (`suites/debug-agent.yaml`, offline analyst, deterministic checks):

| Metric | Result |
|---|---|
| Eval suite (10 cases: sample, generated noisy logs, prompt-injection-in-logs) | **10 / 10 pass** (95% Wilson CI 72–100%) |
| Error grouping on noisy multi-service logs | exact (2 groups, 5 + 2 occurrences) |
| False `RESOLVED` verdicts | 0 (hard gate) |
| Drafted tests that fail before the fix and pass after it | **2 / 2** (`RegressionTestFailToPassTest`) |
| Logged failures reproduced at the logged line (`--reproduce`) | **2 / 2** |

Before this change the same suite scored 9/10: the offline analyst wrote test skeletons that could not run.

> **About this repository.** This is a clean-room demo of a pattern I built and use professionally.
> It was written from scratch for this repository and contains no employer code, data or configuration.
> The logs and the `sample-app` are synthetic.

## What it does

```
logs (NDJSON) ─▶ group errors ─▶ locate class + line ─▶ diagnose ─▶ regression test ─▶ reproduce ─▶ verify in post-fix logs
```

1. **Read logs.** Parses a Kibana-style export, one JSON document per line.
2. **Group errors.** Finds the root exception (the last `Caused by`), skips JDK and framework frames,
   and groups entries by exception type and application method, so a bug that fired 300 times is investigated once.
3. **Locate the source.** Maps the top application frame to the file and line and pulls the surrounding code.
4. **Diagnose.** An `Analyst` returns the root cause, a suggested fix and a regression test.
   The offline analyst builds the test's inputs from the method signature (`InputSynthesizer`):
   empty collections, an unknown key, zero. These are the inputs behind most `NullPointerException`
   and `/ by zero` failures. It never guesses `null`, because that would cause a different failure.
5. **Reproduce (optional, `--reproduce`).** `Reproducer` compiles the source with the JDK's own compiler,
   runs the synthesised call and checks for the same exception type at the same class, method and line
   as the log. This is the "fails before the fix" half of a regression test.
6. **Verify.** Re-reads logs captured after the fix and reports each error as `RESOLVED` or `STILL OCCURRING`.

## Run it

Requires JDK 17 or newer (or just Docker, see below). There are no runtime dependencies.

With Maven:

```bash
mvn test                 # unit tests + an end-to-end test on the sample data
mvn compile exec:java    # runs the agent on the sample data
```

Without Maven:

```bash
javac -d build $(find src/main/java -name '*.java')
java -cp build io.github.adit12t.debugagent.DebugAgent --reproduce
```

Output:

```
NullPointerException       x3  DiscountService.java:17      RESOLVED  repro: CONFIRMED
ArithmeticException        x2  OrderService.java:25         STILL OCCURRING  repro: CONFIRMED
Report: out/report.md
```

The full output for the sample data (report and both regression tests) is in
[docs/sample-output/](docs/sample-output/).

### With Docker

No JDK or Maven needed. The image compiles the agent with the JDK alone and runs it as a non-root user.

```bash
docker compose run --rm agent                                    # sample data, report in ./out
ANTHROPIC_API_KEY=sk-... docker compose run --rm agent           # Claude analyst instead of the rules
```

Your own logs and source (mounted read-only):

```bash
LOGS_DIR=~/incident-42 SOURCE_DIR=~/my-service/src/main/java docker compose run --rm agent \
  --logs /input/logs/app.ndjson --after-logs /input/logs/after.ndjson \
  --source-root /input/src --app-package com.mycompany --out /out
```

Without Compose: `docker build -t java-debugging-agent . && docker run --rm -v "$PWD/out:/out" java-debugging-agent`.
On Linux, add `AGENT_USER="$(id -u):$(id -g)"` before `docker compose` (or `--user` with `docker run`) so the files in `./out` belong to you.

### Options

| Option | Default | Meaning |
|---|---|---|
| `--logs` | `sample-data/logs-before.ndjson` | Logs to investigate |
| `--after-logs` | `sample-data/logs-after.ndjson` | Logs captured after the fix, for verification |
| `--source-root` | `sample-app/src/main/java` | Where the application source lives |
| `--app-package` | `demo.orders` | Package prefix that marks "our" code in a stack trace |
| `--out` | `out` | Where the report and test drafts are written |
| `--reproduce` | off | Compile the source and run each synthesised call to confirm the logged failure. **This runs your code**: use it only on code with no side effects (database, network, file writes) when objects are built or methods are called. |

With Maven, pass them as `-Dexec.args="--logs my-logs.ndjson --app-package com.mycompany"`.

## Two analysts

| Analyst | When it is used | What it produces |
|---|---|---|
| `RuleBasedAnalyst` | Default. No API key needed. | Root cause and fix from rules for common exceptions, plus an **executable** regression test when inputs can be synthesised (a skeleton otherwise) |
| `ClaudeAnalyst` | When `ANTHROPIC_API_KEY` is set | Root cause, fix and a **complete** JUnit 5 test written by Claude |

`ClaudeAnalyst` calls the Anthropic Messages API. Set `ANTHROPIC_MODEL` to choose the model.
If the call fails for any reason, the run falls back to the offline analyst.
The published sample output was produced with the offline analyst.

## Design decisions

- **Fingerprint by exception type and method, not line number.** Line numbers move when a file is edited;
  the fingerprint has to survive the fix so verification can compare before and after.
- **Root cause first.** The last `Caused by` is the real failure; wrapper exceptions only say where it surfaced.
- **Verification is part of the pipeline.** A suggested fix is not done until the logs say the error stopped.
- **A regression test must fail first.** A test that has never failed proves nothing, so the agent checks
  that its inputs trigger the logged exception and the repository test checks the fail-to-pass cycle.
- **Edge inputs, never `null`.** Synthesised inputs stay inside the method's contract, so the failure
  that reproduces is the one in the logs, not a new one caused by the test.
- **The model is behind an interface.** The pipeline is deterministic and testable; only the diagnosis step is swappable.

## Layout

```
src/main/java/.../debugagent   the agent (DebugAgent is the entry point)
src/test/java/.../debugagent   JUnit 5 tests
sample-app/                    small Java app with two deliberate bugs (read; compiled only by --reproduce)
sample-data/                   synthetic logs before and after a fix
docs/sample-output/            example report and regression tests for the sample data
Dockerfile, docker-compose.yml container build and one-shot run
```

## Limits of the demo

- Reads log files; it does not query a live Kibana or Elasticsearch instance.
- Does not apply fixes. A developer reviews the fix and the test.
- Input synthesis covers common JDK types and classes in the same source tree; other methods get a skeleton.
- `--reproduce` needs the source to compile on its own (no external dependencies).
- The offline rules cover a handful of exception types.

## License

Apache License 2.0, see [LICENSE](LICENSE) and [NOTICE](NOTICE). Copyright © 2026 Aditya Tripathi. Security reports: see [SECURITY.md](SECURITY.md).
