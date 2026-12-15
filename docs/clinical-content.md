# Clinical content

> ⚠️ **Not medical advice, and not a medical device.** Every clinical decision
> symptree makes comes from a decision tree an operator configures. Authoring
> real trees, having them clinically reviewed, and complying with local
> medical-device and personal-data law is the operator's responsibility.

## Decision trees are content, not code

The repo ships one tree:
`core/src/main/resources/algorithms/symptom_demo_adult-v1.0.0.json`. It is
synthetic — placeholder text with no clinical meaning — and it exercises every
`Urgency` and `ClinicAction` value, so it doubles as the reference example for
the schema (`specs/technical-spec.md` § 2.2).

To add your own, drop a JSON file in that directory and list it in
`AlgorithmSeedLoader.KNOWN_ALGORITHMS`. Trees are validated at ingestion: every
text-bearing field must carry every language the clinic allows, or the tree is
rejected. Clinics enable and disable trees individually; a new clinic has none
enabled.

Each node carries `{ru, en}` text, so switching language mid-session with
`/language` re-renders the same tree; the bot's own chrome comes from
`messaging/src/main/resources/i18n/`. Urgency drives the outcome: an
`emergency` conclusion skips booking and tells the patient to seek immediate
care; `self_care` and `pharmacy` conclusions offer no appointment.

## Demo clinic data

The placeholder tree says little in a real session. For a demo worth clicking
through, seed the local stack once it is up:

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

## Without a working LLM key

A real `OPENAI_API_KEY` is what lets the bot understand free text.
`.env.example` ships a placeholder so core boots and the bot answers `/start`;
core checks the variable is non-blank but never validates it.

With a bad key every LLM call fails and the bot runs in **button-only mode**:
the first symptom complaint is answered with the clinic's enabled trees as
buttons, picking one starts the walk, and tapping options walks it to a
conclusion. A clinic with no tree enabled is told there is no scenario for the
complaint. Typed replies are not understood until the key works. Each LLM call
is given 10 seconds and is not retried, so a slow LLM degrades the same way as
a failing one.
