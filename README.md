# symptree

[![CI](https://github.com/ragnor-rs/symptree/actions/workflows/ci.yml/badge.svg)](https://github.com/ragnor-rs/symptree/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)
![JDK 21](https://img.shields.io/badge/JDK-21-orange.svg)

Multi-tenant symptom triage and appointment booking for clinics, in Kotlin.

A patient describes a complaint to a clinic's Telegram bot in free text. An LLM
maps the text onto a **deterministic decision tree**, the tree reaches a triage
conclusion (urgency, specialist, optional tests), and the bot books the first
free slot from the clinic's own schedule. Staff manage doctors, schedules and
bookings in a web admin panel.

> **Not medical advice, and not a medical device.** Every clinical decision
> comes from a tree the operator configures; the shipped demo tree is
> placeholder text. See [Clinical content](docs/clinical-content.md).

## How it works

The LLM is **never allowed to make a clinical decision**. It has three jobs:

1. Classify intent — symptom, booking, service question, or something for a human.
2. Pick which of the clinic's trees a complaint belongs to, or none.
3. Map a free-text reply onto one of the current node's options.

Everything else is a deterministic walk over a versioned tree.

```mermaid
sequenceDiagram
    actor P as Patient
    participant B as messaging (bot)
    participant C as core
    participant L as LLM
    P->>B: "my head hurts since morning"
    B->>C: ingress message
    C->>L: classify intent
    L-->>C: SYMPTOM
    C->>L: pick a tree
    L-->>C: headache tree
    C->>C: validate against legal next states
    C-->>B: next question + options
    B-->>P: question with buttons
    P->>B: reply (tap or free text)
    Note over C: walk repeats until a conclusion
    C-->>B: conclusion: urgency, specialist, slot
    B-->>P: "Book Dr X at 09:00?"
```

*One triage turn: the bot forwards the message, core asks the LLM only to
classify and map, checks every answer against the tree before acting on it,
and returns semantic codes the bot renders in the patient's language.*

A hallucinated option is rejected rather than followed. If the LLM is down, the
bot falls back to buttons and keeps working.

## Architecture

```mermaid
flowchart LR
    patient([Patient]) --> tg[Telegram]
    tg --> messaging
    staff([Clinic staff]) --> admin[admin-panel<br/>React SPA + nginx]
    subgraph backend [core]
        api[Ktor REST API]
    end
    messaging -->|HTTP| api
    admin -->|"/api"| api
    api --> pg[(Postgres)]
    api --> llm[OpenAI]
```

*Patients reach `core` through the bot, staff through the admin panel; only
`core` talks to Postgres and the LLM.*

- **No shared code.** `messaging`, `core` and `admin-panel` deploy
  independently and meet only over HTTP. The wire contract is pinned by golden
  JSON in [`contracts/`](contracts/README.md), so a renamed field breaks a
  build, not production.
- **Semantic backend.** `core` emits codes; the bot and the panel own every
  translated string. A new messaging platform is one adapter behind
  `port/MessagingPort`.
- **Deliberately plain.** Raw JDBC, no ORM, no DI framework, config from
  environment variables only.

## Quickstart

Requires **JDK 21**, **Docker** and **Node 20+**.

```bash
cp .env.example .env && set -a; source .env; set +a   # dev placeholders
docker compose up -d postgres
./gradlew :core:shadowJar && java -jar core/build/libs/core.jar   # run from repo root; stays in the foreground
```

In a second terminal, create a clinic (prints a one-time admin password), enable the demo tree and start the admin panel:

```bash
set -a; source .env; set +a
curl -X POST http://localhost:8080/api/v1/clinics \
  -H "X-API-Key: $PLATFORM_ADMIN_API_KEY" -H 'Content-Type: application/json' \
  -d '{"slug":"demo-clinic","name":"Demo Clinic","default_language":"ru",
       "allowed_languages":["ru","en"],"admin_email":"admin@demo.test"}'
curl -X POST http://localhost:8080/api/v1/clinics/demo-clinic/algorithms/symptom_demo_adult/enable \
  -H "X-API-Key: $PLATFORM_ADMIN_API_KEY"

cd admin-panel && npm install && npm run dev   # http://localhost:5173
```

Free text needs a real `OPENAI_API_KEY` in `.env`; with the placeholder the bot
runs button-only ([details](docs/clinical-content.md#without-a-working-llm-key)).

**The bot.** Put a [BotFather](https://t.me/botfather) token in `.env` as
`TELEGRAM_BOT_TOKEN`, then in another terminal:

```bash
set -a; source .env; set +a   # picks up the token
./gradlew :messaging:shadowJar && java -jar messaging/build/libs/messaging.jar
```

**Everything in Docker.** The images copy prebuilt artifacts, so build first:

```bash
./gradlew :core:shadowJar :messaging:shadowJar :admin-panel:buildSpa
docker compose up -d --build   # admin panel on http://localhost
```

Without a bot token the `messaging` container exits cleanly and the rest keeps
running.

**Demo data.** `./scripts/demo-data/seed-local.sh` loads eight RU + EN symptom
trees and eight doctors — demo text, never for real patients
([details](docs/clinical-content.md#demo-clinic-data)).

## Documentation

| | |
|---|---|
| [CONTRIBUTING.md](CONTRIBUTING.md) | Prerequisites, the gate (`./gradlew detekt test`), constraints, commits |
| [docs/clinical-content.md](docs/clinical-content.md) | Decision trees, demo data, behaviour without an LLM key |
| [docs/router-eval.md](docs/router-eval.md) | Scoring the LLM router against the real model, latest scores |
| [contracts/README.md](contracts/README.md) | Golden wire-contract fixtures |
| [specs/](specs/) | Requirements, technical spec, testing spec, feature records |
| [SECURITY.md](SECURITY.md) | Reporting a vulnerability |
| [CHANGELOG.md](CHANGELOG.md) | Release history |

## Known limitations

- Of the three `/start` goals only **symptom consultation** works; booking and service info reply "coming soon".
- A complaint matching no enabled tree gets "no scenario" rather than a human handoff.
- Declining offered slots three times ends with "contact the clinic", not a date picker.
- A reminder for a booking made under 24h ahead fires almost immediately.
- The weekly-hours grid is replace-on-save: `PUT` replaces a doctor's whole set.
- A clinic-admin login is seeded only at clinic creation; none can be added later.
- One bot process serves one clinic.
- No connection pool — each call opens a `DriverManager` connection.
- The WhatsApp adapter is shape-locked but unimplemented (`TODO()`).
- PII encryption keys live in the deployment's secret store, with no rotation tooling.

## Roadmap

Planned work is tracked in the [0.4.0 milestone](https://github.com/ragnor-rs/symptree/milestone/1).

## Tech stack

Kotlin 2.2.20 (JVM 21) · Ktor 3.0.3 + Netty · PostgreSQL via raw JDBC ·
kotlinx-serialization · kotlinx-coroutines · Gradle 9.2.1 · Detekt 1.23.8 ·
JUnit 5 + Testcontainers · Vite + React + TypeScript + Vitest

## License

[MIT](LICENSE) © 2026 Renat Sarymsakov
