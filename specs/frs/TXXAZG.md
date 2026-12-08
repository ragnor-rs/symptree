---
title: Button-only journey entry when the LLM is unavailable
milestone: M3
status: active
archived_at: null
id: fr_01M9B0GF844NQK6MMFHATXXAZG
created_at: 2026-12-08T14:21:50Z
---

## Requirement

A patient can start and complete a symptom journey while the LLM router is down or slow. requirements.md § 2.3 requires the system to be safely degradable: if the LLM is unavailable, the bot falls back to button-only mode. FR-PWVTT4 (AC-PWVTT4.9) covers the mid-walk free-text mapping only. This FR covers the two places that requirement did not reach:

- **Journey entry.** Picking which tree a complaint belongs to needs two LLM calls (intent classification, then algorithm selection). When either fails, the patient is offered the clinic's enabled trees as buttons instead of an error.
- **Button taps mid-walk.** A tap's payload is one of the current node's option values. It advances the walker directly, with no LLM call, so a walk keeps moving on taps for as long as the outage lasts.

References: requirements.md § 2.3 (LLM auxiliary contract, safe degradation); technical-spec.md § 3.2 (ingress outcome model), § 4.2 (error handling), § 3.5 (`LlmRouterClient` port); FR-PWVTT4 (session + LLM router); FR-VWRNDR (semantic outcome contract).

## Acceptance Criteria

- AC-TXXAZG.1: When `LlmRouterClient.classifyIntent` or `LlmRouterClient.selectAlgorithm` throws (network error, 5xx, timeout) during the pre-pick step, `SessionService.applyStep` returns `StepResult.TreePickerPrompt` listing exactly the clinic's enabled algorithms, each with its id and multilingual name. No exception escapes, the LLM call is not retried within the request, the session stays active with no algorithm pinned, and an `llm_unavailable` turn is appended to `history`. The ingress route answers `200` with an `IngressOutcome.TreePicker` whose options carry a `tree:<algorithm id>` payload and the tree name localized by `core`; it never answers `500 internal_error` for an LLM outage. A clinic with no enabled algorithm has nothing to offer, so the same failure returns `StepResult.NoAlgorithmMatch` instead of an empty picker.
- AC-TXXAZG.2: `SessionService.pickAlgorithm(session, algorithmId)` starts the walk on the picked tree with no LLM call: it pins the algorithm at its entry node and returns the same `StepResult.NextPrompt` an LLM pick of that tree returns. The ingress route routes a `tree:<id>` callback to it when the session has no algorithm pinned. An id outside the clinic's enabled set, or an unparseable one, re-offers the picker and pins nothing.
- AC-TXXAZG.3: Mid-walk, a reply equal to one of the current node's option values advances the walker without calling the LLM. A walk entered through the tree picker runs to its conclusion on button taps while every LLM call fails.
- AC-TXXAZG.4: `messaging` mirrors the `TreePicker` outcome and renders it as one vertical menu: the notice `bot.symptom.tree_picker` (present in every language bundle) above one button per tree, each button's id being `core`'s payload verbatim.
- AC-TXXAZG.5: Tests drive journey entry with a failing `FakeLlmRouterClient` and assert the button fallback at the service and at the ingress route.
- AC-TXXAZG.6: A slow LLM degrades like a failing one. `OpenAiLlmRouterClient` bounds every call with a request timeout (default 10 seconds) and makes no retry within a request. A timed-out call surfaces as an ordinary exception, not a coroutine cancellation, so the fallbacks above take it. Two timed-out calls fit inside the 30 seconds `messaging` waits for `core`.

## Technical Design

- **Where the fallback sits:** `SessionService.applyPrePickStep` wraps each of its two LLM calls; `CancellationException` propagates, every other exception becomes the tree picker. Failures outside those two calls (a clinic with no enabled algorithms, a database error) are not treated as an LLM outage.
- **Intent is unknown when classification fails.** The patient may have meant booking or a question rather than a symptom. Offering the trees is still the safe degradation: the patient picks a tree or returns to the menu with `/start`.
- **One way into a walk.** `SessionService.enterAlgorithm` pins the tree and returns the entry prompt for both the LLM pick and the button pick, so the two cannot drift. The `pre_pick` history turn records `llm_intent` for an LLM pick and `source: button` for a button pick.
- **Wire contract:** `IngressOutcome.TreePicker { options: List<Option> }` is the 15th outcome variant. Option values are opaque routing payloads, as for `NextQuestion`; the frontend sends the tapped value back as `callbackData`. The `tree:` prefix is built and parsed only in `core`'s `BotIngressRoutes`.
- **Stale buttons:** a `tree:` callback on a session that already has a tree pinned is not a pick; it falls through to the ordinary step.
- **Mid-walk taps:** `SessionService.applyMidWalkStep` matches the reply against the node's option values before calling the LLM. The walker still validates the transition.

## Testing

Per testing-spec.md. Specifically:

- `SessionServiceTest`: both failing LLM calls produce the picker and record an `llm_unavailable` turn naming the failed call; the picker lists exactly the enabled trees; a clinic with none enabled gets `NoAlgorithmMatch`; a button pick equals an LLM pick in prompt and session state; a non-enabled or unparseable id re-offers the picker; taps complete a walk with the LLM down and zero mapping calls.
- `BotIngressRoutesTest`: with a failing router, a complaint answers `200` with `TreePicker`, and the `tree:<id>` callback answers the entry `NextQuestion`; an unparseable `tree:` payload re-offers the picker; a stale `tree:` button mid-walk neither swaps the tree nor moves the walk.
- `OpenAiLlmRouterClientTest`: against a server that never answers, a call fails near its timeout with a non-cancellation exception after exactly one request.
- `IngressRendererTest` pins the rendered picker; `OutcomeKeyCoverageTest` and `BundleParityTest` hold the new catalog key to every bundle.

## Notes

- Tracked as GitHub issue #9.
- A clinic with many enabled trees gets one button per tree; platform limits on menu size are not handled here.
