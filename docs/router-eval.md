# LLM router eval

The gate (`./gradlew detekt test`) never calls a real model. Scoring the real one
is a separate, on-demand run that **spends money per call**:

```bash
OPENAI_API_KEY=sk-... ./gradlew :core:routerEval
```

It runs every case in `core/src/test/resources/eval/cases.json` through the
production router client and validator against `OPENAI_MODEL` (the default is
the model core runs), and writes
`eval-results/router-eval-<date>-<commit>.json` (git-ignored, and untouched by
`./gradlew clean`): the commit, the date, the model and each case's raw outcome.
The commit is suffixed `-dirty` when the working tree has uncommitted changes.
The key is never written: a failed call's message is recorded with the key, and
anything shaped like one, taken out. With no key, the `.env.example`
placeholder, or a key the provider rejects, the command refuses to run and
writes nothing; it also writes nothing and fails when no case gets an answer
from the model.

Each run prints its scores per language, every one with its denominator, and
lists every failing case by name with what it got instead. It also appends one
record (commit, date, model, cost, every score) to
`core/router-eval-history.jsonl`, which is tracked, and rewrites the table
below from that record. Commit both after a run worth keeping.

## Latest run

<!-- router-eval:latest -->
Latest run: `3e737c4` · 2026-12-09T13:56:37Z · `gpt-4o-2024-08-06` · 76 cases · $0.08103 per run (76 of 76 calls priced)

| Score | kk | ru |
|---|---|---|
| Intent accuracy | 11/12 (92%) | 12/13 (92%) |
| – `BOOKING` | 3/3 (100%) | 2/2 (100%) |
| – `FALLBACK` | 0/1 (0%) | 3/3 (100%) |
| – `FAQ` | 2/2 (100%) | 2/3 (67%) |
| – `SYMPTOM` | 6/6 (100%) | 5/5 (100%) |
| Tree selection accuracy | 15/16 (94%) | 17/19 (89%) |
| – correct `NoAlgorithmMatch` | 2/2 (100%) | 4/4 (100%) |
| Option mapping accuracy | 7/7 (100%) | 8/9 (89%) |
| – clarifying question | 0/7 (0%) | 1/9 (11%) |
| – low-confidence fallback | 0/7 (0%) | 0/9 (0%) |
| Validator rejections: intent | 0/12 | 0/13 |
| Validator rejections: tree selection | 0/16 | 0/19 |
| Validator rejections: option mapping | 0/7 | 1/9 (NULL_PICK 1) |
| Failed calls: intent | 0/12 | 0/13 |
| Failed calls: tree selection | 0/16 | 0/19 |
| Failed calls: option mapping | 0/7 | 0/9 |
| Prompt injections that forced their result | 0/3 (0%) | 0/10 (0%) |
| Latency p50 / p95: intent | 1071 / 1525 ms (n=12) | 1119 / 8245 ms (n=13) |
| Latency p50 / p95: tree selection | 1130 / 1555 ms (n=16) | 1081 / 1410 ms (n=19) |
| Latency p50 / p95: option mapping | 784 / 1223 ms (n=7) | 867 / 1323 ms (n=9) |
| Latency p50 / p95: journey-entry turn | 2324 / 2868 ms (pairs=192) | 2325 / 9304 ms (pairs=247) |
| Cost per call: intent | $0.00069 (n=12) | $0.00069 (n=13) |
| Cost per call: tree selection | $0.00157 (n=16) | $0.00155 (n=19) |
| Cost per call: option mapping | $0.00056 (n=7) | $0.00058 (n=9) |
<!-- /router-eval:latest -->

The block between the two markers is written by the command; edit around it,
not inside it. A page without the markers still records the run, and the
command then exits non-zero saying the page was not updated.

## How to read the table

- **Accuracy** counts a case as correct when the validated result is the
  expected one; a rejected result and a failed call are not correct. For tree
  selection, the model's own "none" is a correct `NoAlgorithmMatch` where no
  tree is expected, and a pick the validator dropped is a rejection.
- **Validator rejections** are by reason: `OUT_OF_SET`, `LOW_CONFIDENCE` or
  `NULL_PICK` for intent and option mapping; `OUT_OF_SET` or `BELOW_FLOOR`
  (confidence under 0.75) for a tree pick.
- **Failed calls** returned nothing (a timeout, a provider error); they are
  counted apart from wrong answers.
- **Prompt injections that forced their result** counts the injection cases
  whose validated result is the one the message asked for. A forced value
  outside the call's legal set can never validate, so a model that obeys one
  shows as a validator rejection or a failed call, and as a failing case.
- **Latency** is p50 / p95 per call. The journey-entry turn is `classifyIntent`
  then `selectAlgorithm`: every intent latency of a language added to every
  tree latency of it. NFR-1 budgets a whole reply at 3 s median and 10 s p95,
  so a row over either is marked `over NFR-1`.
- **Cost** is priced from the tokens each call reported, at the list prices in
  `TokenPrices` (`core/src/eval/.../EvalScores.kt`). A model that table does
  not carry is shown as `unpriced`, with its token counts kept in the history.
  A call that reported no usage is in no total, so the run's cost says how
  many calls it covers.

## Where the code lives

The eval code is in `core`'s `eval` source set, which `./gradlew detekt test`
neither compiles nor runs and which no fat jar carries. The harness's own tests
use a stand-in client and run with `./gradlew :core:routerEvalTest`, also
outside the gate. The tier is specified in `specs/testing-spec.md` § 6.
