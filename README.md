# symptree

Multi-tenant symptom triage and appointment booking for clinics, in Kotlin.

A patient messages a clinic's Telegram bot in their own language and describes a
complaint in free text. An LLM maps that text onto a **deterministic decision
tree**, the tree produces a triage conclusion (urgency, recommended specialist,
optional tests with prep notes), and — when the conclusion calls for it — the bot
books the first available slot from the clinic's own doctor schedule and sends
reminders. Clinic staff manage doctors, schedules, sessions and bookings from a
web admin panel.

> **Not medical advice, and not a medical device.** symptree is triage-routing
> infrastructure. It makes no diagnosis of its own: every clinical decision comes
> from the decision tree an operator configures. This repository ships **one
> synthetic demo tree** whose content is placeholder text with no clinical
> meaning. Authoring real trees, having them clinically reviewed, and complying
> with local medical-device and personal-data law is the operator's
> responsibility. See [Clinical content](#clinical-content).

## Why it's built this way

The interesting constraint is that **an LLM is never allowed to make a clinical
decision.** It has exactly three jobs:

1. Classify intent — is this message a symptom, a booking request, a service
   question, or something for a human?
2. Pick which of the clinic's trees a symptom complaint belongs to, or none.
3. Map a free-text reply onto one of the current tree node's options.

Everything else is a deterministic walk over a versioned tree. Every LLM output
that would affect state is validated against the walker's view of legal next
states first, so a hallucinated option is rejected rather than followed. If the
LLM is unavailable the bot degrades to button-only mode and keeps working.

## Architecture

Three independently-deployable pieces that share no code — only HTTP contracts:

```
core/         Ktor REST API + Postgres (raw JDBC). Symptomizer engine, LLM
              router, tree walker, scheduler, booking, clinic-admin REST.
messaging/    Telegram + WhatsApp bots. Owns ALL user-facing chrome and i18n.
admin-panel/  Vite + React + TS SPA for clinic staff.
```

`messaging` has no compile-time dependency on `core`; it talks over HTTP via
`client/CoreClient.kt`. Adding a messaging platform means adding one adapter
behind `port/MessagingPort` — no handler changes. The backend emits **semantic
DTOs only** (urgency and specialist as codes); the frontend owns every
translated string.

The ingress contract is pinned by golden JSON under [`contracts/`](contracts/README.md):
`core`'s tests rewrite a fixture and fail when the wire changes, and every client
decodes every fixture in its own tests, so a renamed or removed field breaks a
build rather than production.

Deliberate choices: raw JDBC, no ORM. No DI framework — dependencies are wired
by hand from `main()`. Config comes from environment variables only.

## Quickstart

Requirements: **JDK 21**, **Docker** (for Postgres and the test suite),
**Node 20+** (for the admin panel).

```bash
# 1. Config — dev-only placeholders, enough to boot the whole stack as-is.
#    `docker compose` reads .env automatically; `set -a` also exports it to
#    this shell for the jars below. Do this FIRST: the postgres image refuses
#    to initialize without a password.
cp .env.example .env
set -a; source .env; set +a

# 2. Postgres
docker compose up -d postgres

# 3. Backend — migrations apply at startup, the demo tree is seeded automatically.
#    Run from the repo root: migrations are read from ./database.
./gradlew :core:shadowJar && java -jar core/build/libs/core.jar

# 4. Create a clinic (returns a one-time admin password)
curl -X POST http://localhost:8080/api/v1/clinics \
  -H "X-API-Key: $PLATFORM_ADMIN_API_KEY" -H 'Content-Type: application/json' \
  -d '{"slug":"demo-clinic","name":"Demo Clinic","default_language":"ru",
       "allowed_languages":["ru","en"],"admin_email":"admin@demo.test"}'

#    A new clinic has no tree enabled. Enable the demo tree for it:
curl -X POST http://localhost:8080/api/v1/clinics/demo-clinic/algorithms/symptom_demo_adult/enable \
  -H "X-API-Key: $PLATFORM_ADMIN_API_KEY"

# 5. Admin panel
cd admin-panel && npm install && npm run dev     # http://localhost:5173
```

**A real `OPENAI_API_KEY` is required to understand free text.** `.env.example`
ships a placeholder so core boots and the bot answers `/start`. With a bad key
every LLM call fails and the bot runs in button-only mode: the first symptom
complaint is answered with the clinic's enabled trees as buttons, picking one
starts the walk, and tapping options walks it to a conclusion. A clinic with no
tree enabled is told there is no scenario for the complaint. Typed replies are
not understood until the key works. Each LLM call is given 10 seconds and is
not retried, so a slow LLM degrades the same way as a failing one. Core checks the variable is non-blank
but never validates it, so there is no way to boot without *something* there.

To run the bot, add a [BotFather](https://t.me/botfather) token to `.env`
(`TELEGRAM_BOT_TOKEN=`) and point it at the clinic:

```bash
set -a; source .env; set +a
export BACKEND_URL=http://localhost:8080
./gradlew :messaging:shadowJar && java -jar messaging/build/libs/messaging.jar
```

### Full stack in Docker

`docker-compose.yml` also defines `core`, `messaging` and `admin-panel`. Those
three images **copy prebuilt artifacts** rather than compiling inside the image,
so they must be built first — on a fresh clone `docker compose up -d` otherwise
fails with `"/core/build/libs/core.jar": not found`:

```bash
./gradlew :core:shadowJar :messaging:shadowJar :admin-panel:buildSpa
docker compose up -d --build
```

`core`, `postgres` and `admin-panel` (on
[http://localhost](http://localhost), where nginx reverse-proxies `/api` → core)
come up fine without a bot token. The `messaging` service needs a real
`TELEGRAM_BOT_TOKEN` in `.env`: with the variable empty it logs
`Telegram disabled … Bot module idle` and exits 0, leaving the other three
services running normally.

### Demo clinic data

The shipped demo tree is placeholder text, so a bot session on it says little.
For a demo worth clicking through, seed the local stack (once it is up):

```bash
./scripts/demo-data/seed-local.sh
```

It creates the bot's clinic (`CLINIC_SLUG`) if missing and prints its one-time
admin password, loads eight symptom trees in RU + EN (headache, sore throat,
chest pain, abdominal pain, back pain, cough and fever, rash, palpitations and
blood pressure), disables the placeholder tree, sets Almaty time with a
2-hour minimum booking lead, and adds eight doctors covering every specialist
those trees route to. A re-run leaves what exists alone.

⚠️ **The tree content is demo text, not clinically reviewed** — written from
widely published triage red flags so a walk reads like a consultation. Never
use it with real patients. The trees are test resources
(`core/src/test/resources/demo/algorithms/`, held by `DemoTreeCatalogueTest`)
and core never seeds them; edit `scripts/demo-data/gen_trees.py` and re-run it
to change them.

## What a session looks like

Walking the shipped demo tree in Russian. The questions are placeholder text —
a real deployment substitutes its own tree, and the chrome around it is identical:

```
you › /start
bot › Здравствуйте! Я помогу разобраться с симптомами и записаться к врачу.
bot › Чем я могу вам помочь?
      [🩺 Разобраться с симптомами] [📅 Записаться к врачу] [ℹ️ Узнать об услугах]

you › 🩺 Разобраться с симптомами
bot › Расскажите, пожалуйста, что вас беспокоит.

you › признак B у меня есть                    ← free text, mapped by the LLM
bot › ДЕМО, вопрос 1: признак A присутствует?
      [Да] [Нет]
you › Нет
bot › ДЕМО, вопрос 2: признак B присутствует?
      [Да] [Нет]
you › Да

bot › ⚠️ ДЕМО-исход 2: пример срочного исхода с анализами.
      ДЕМО: пример действия — предлагается запись к специалисту.
      Предварительные исследования: demo_test_a, demo_test_b
bot › Готовы записаться на приём?
      [Записаться сейчас]

you › Записаться сейчас
bot › Доктор Демо Невролог — 21.10 09:00 — подтвердить запись?
      [✅ Да, записаться] [🔄 Другое время]
you › ✅ Да, записаться
bot › Готово! Вы записаны к Демо Невролог на 21.10 09:00. Мы пришлём напоминание.
```

Switching language mid-session with `/language` re-renders the same tree in
English — the tree carries `{ru, en}` text per node, and the bot chrome comes
from `messaging/src/main/resources/i18n/`. Urgency drives the outcome: an
`emergency` conclusion skips booking entirely and tells the patient to seek
immediate care; `self_care` and `pharmacy` conclusions offer no appointment.

## Clinical content

Decision trees are **content, not code**. The repo ships
`core/src/main/resources/algorithms/symptom_demo_adult-v1.0.0.json`: a synthetic
tree that exercises every `Urgency` and `ClinicAction` value so it doubles as the
reference example for the schema (documented in `specs/technical-spec.md` § 2.2).

To add your own, drop a JSON file in that directory and list it in
`AlgorithmSeedLoader.KNOWN_ALGORITHMS`. Trees are validated at ingestion: every
text-bearing field must carry every language the clinic allows, or the tree is
rejected. Clinics enable and disable trees individually.

## Development

```bash
./gradlew build            # everything, including the SPA
./gradlew detekt test      # the gate — must be green to merge
./gradlew :core:shadowJar  # fat jar
```

`./gradlew test` runs JUnit 5 for the JVM modules **and** Vitest for the SPA, so
it needs Node on the PATH. The integration tests use Testcontainers, so **Docker
must be running** — a cached `UP-TO-DATE` pass can otherwise hide a stopped
daemon. Verify properly with:

```bash
./gradlew clean detekt test --rerun-tasks --no-build-cache
```

Current suite: 479 tests (core 393, messaging 51, admin-panel 35).

### LLM router eval

The gate never calls a real model. Scoring the real one is a separate, on-demand
run that **spends money per call**:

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

How to read the table:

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

The eval code lives in `core`'s `eval` source set, which `./gradlew detekt test`
neither compiles nor runs and which no fat jar carries. The harness's own tests
use a stand-in client and run with `./gradlew :core:routerEvalTest`, also
outside the gate.

See [CONTRIBUTING.md](CONTRIBUTING.md) for conventions and
[SECURITY.md](SECURITY.md) for vulnerability reporting.

## Known limitations

- The `/start` menu offers three goals but only **symptom consultation** is
  implemented. `appointment_booking` and `service_info` reply with a
  "coming soon" message.
- A complaint that matches no enabled tree returns a "no scenario for this
  complaint" message rather than falling back to a human handoff.
- Declining offered slots three times ends the flow by telling the patient to
  contact the clinic directly, instead of offering a date picker.
- The pre-visit reminder for a booking made less than 24h ahead fires almost
  immediately rather than being suppressed.
- The admin panel's weekly-hours grid is replace-on-save: the `PUT` replaces a
  doctor's full set rather than patching individual intervals.
- A clinic-admin login is seeded only when the clinic is created; there is no
  endpoint to provision an admin for an existing clinic.
- One bot process serves one clinic.
- No connection pool — connections come from `DriverManager` per call.
- The WhatsApp adapter is shape-locked but unimplemented (`TODO()`).
- PII encryption keys live in the deployment's secret store; there is no key
  rotation tooling.

## Roadmap

Tracked as FRs under `specs/frs/`:

| | |
|---|---|
| `KYKC8T` | Direct specialty-based booking in the bot |
| `6AXT7Z` | Editable clinic service-info shown in the bot |
| `FXJEVE` | Editable clinic settings in the admin panel |
| `A4ZDFW` | Per-clinic private algorithm catalog |
| `2VQ7CA` | Slot-selection strategies (`round_robin`, `least_busy`) + doctor identity |
| `TNWP9R` | HL7v2 adapter — federate an existing hospital information system |

Beyond those: the WhatsApp adapter, Turkish alongside it, and per-region data
residency.

## Tech stack

Kotlin 2.2.20 (JVM 21) · Ktor 3.0.3 + Netty · PostgreSQL via raw JDBC ·
kotlinx-serialization · kotlinx-coroutines · Gradle 9.2.1 · Detekt 1.23.8 ·
JUnit 5 + Testcontainers · Vite + React + TypeScript + Vitest

## License

[MIT](LICENSE) © 2026 Renat Sarymsakov
