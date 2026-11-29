# #142: remote Contextual Stress and Emotion Pacing acceptance

This is an acceptance plan, not a capability advertisement or a protocol change.

## Preregistered stress contrasts

Observe the marked homograph only, not accents or casing on surrounding words. No averaging a miss on either meaning into a pass.

| Semantic cue | Synthetic text | Expected target |
|---|---|---|
| castle | Старий замок стоїть на горі. | за́мок |
| lock | На дверях висів замок. | замо́к |
| flour | Пшенична мука лежала в мішку. | мука́ |
| torment | Нестерпна мука не давала йому заснути. | му́ка |
| explicit contrary spelling | На дверях висів за́мок. | за́мок |
| exact dictionary rule over author spelling | User rule: замок = замо́к; input: Це за́мок. | замо́к |
| phrase rule over classifier | User rule: старий замок = старий замо́к; input: Старий замок стоїть на горі. | замо́к |
| abstention/error | Stub returns null, throws, or returns a non-candidate | Explicit/user marks unchanged; otherwise report baseline choice, not contextual success |

Record raw-model target, selected model variant/checksum, the dictionary-only and dictionary+bundled neural baselines, selected mark, IPA stress placement, actual rendered PCM, and audibility separately. A fake resolver exercises branch mechanics only. Do not invent a broad replacement heuristic if the selected pinned model/fallback fails held-out meaning contrasts.

## Proposed invariants (no wire change)

- Never reaccent prepared bytes on the server. Reader has the original source, custom overrides, normalization and routing. Hold one immutable override/calibration snapshot for a preparation operation, and make author marks and user pronunciations ineligible for contextual prediction (retain existing exact override precedence). Do not send source spelling, override contents, context windows, or candidate arrays. A contextual mark should only be reported when a valid dictionary candidate was specifically chosen; an abstention is not a contextual success.
- If both live and export are to use identical optional preparation, freeze every decision before emitting its segment; never redo normalization/classification when retrying. For a retry send original serialized bytes only. A valid versioned digest would cover existing prepared text, voice/recipe selection, and any future agreed tempo/pause decisions. A version/revision change may invalidate a cache, not overwrite stored bytes. Plan required fields and arrays must be bounded and complete; absent or mismatched data must fail closed when the option was explicitly requested.
- Existing local Emotion classifies original paragraph/role-group text and derives tempo via fixed 0.93–1.08 multipliers and within-paragraph silence via 120–250 ms. It is not a voice-style model. Local live runs a bounded asynchronous prefetch and deliberately falls back to default tempo/pause on a cache miss; local export can classify synchronously. Therefore readiness must **not** determine the result in a promised remote parity mode. Reader can keep only a bounded lookahead for immutable prepared segments, with delayed classification causing explicit waiting/failure, not hidden neutral. If inference belongs on Server to avoid a client model download, Reader must not claim original-text classifier parity from a Server model seeing prepared text unless equivalence is measured. Do not transmit the original text as a workaround.
- If the eventual split is Reader-owned tempo/pause planning, pass only canonical bounded metadata (e.g. effective speed quantized in thousandths, and typed pause scope and duration in integer milliseconds), not labels, source text, logits or arbitrary model control. Server applies exact effective speed to model encoding, not audio-rate resampling; inserts silence after the actual chosen boundary at the actual output rate (24k or 48k), and preserves the independent existing chapter/block and voice hand-off pause rules. PCM generation and artifact indices belong to Server. A fixed delay at every protocol segment is incorrect if segmentation was only to satisfy a byte/character limit.
- Require mutually negotiated Play and Save profiles, target-specific chosen recipe, exact live Option/PCM identity, Save immutable identity, disconnected seek, cancellation, legacy no-option behavior, and no effect claim from merely accepting metadata. Test neutral and non-neutral cases with an injected stable classifier, positive controls and deliberately changed tempo/pause/retry receipts, source UTF-8 / stress override edge cases, and one model-run proof on real pinned files. Distinguish main FP32 synthesis from optional classifier precision.

## Exact bundled dictionary baseline, without bundled neural accentor

Ran the actual Kotlin dictionary and stressifier against the APK's packaged v2 dictionary: castle passes, lock incorrectly gets `за́мок`; torment passes, flour incorrectly gets `му́ка`. Both candidate pairs exist in the binary, and both senses have nominative noun tags, so these examples cannot be repaired by choosing a fixed dictionary default. The explicit acute, exact user override, and phrase override controls pass. This is **not** model QA and not a test of the bundled neural accentor. Its input is a single lowercased word, so in these position-equivalent baseline examples it cannot introduce sentence-semantic evidence; do not infer its chosen default from the dictionary-only run.

## Upstream references

- The [source token-classifier card](https://huggingface.co/aloudreader/uk-stress-token-classifier) describes sentence-window, target-character span and candidate-vowel inputs. This supports deliberately keeping context-window analysis before final prepared text; its upstream accuracy is not qualification of Reader's exported graph.
- The [upstream cross-encoder card](https://huggingface.co/aloudreader/uk-stress-crossencoder) explicitly identifies the castle/lock vocabulary pair and uses separately supplied candidate glosses. It is a distinct classifier, not interchangeable with the current Android graph. Neither the first-choice dictionary nor pretending to decode semantic meaning from acutes alone is a replacement.
- The [Ukrainian Emotion ONNX publisher](https://huggingface.co/speed-brain-ai/speedbrain-emotion-uk-onnx) describes a dynamic INT8 turn classifier, not an expressive synthesis model. Treat actual C++ ONNX tensor signature, frozen ordered labels, and output timing/pauses as separate qualification gates; do not identify the quantized graph as a genuine FP32 asset.

**Additional parity known from the current Kotlin paths.** Local live adaptive reads one opportunistic emotion decision for the *original block* and applies it to all of that block's role segments; local export passes the classifier into each role segment's synthesis, where it is called on the *role text*. A remote “same as local” switch cannot promise equality with both current algorithms. Use an explicit versioned decision scope with both Play and Save identical; prefer the original paragraph for an initial paired policy if classifier sits on Reader, and state the divergence from local adaptive export rather than silently conflate it. Independently verify that generated local sentence/role timing and Reader-to-Server protocol chunking are not mistaken for the same boundary.

The upstream tok-v5 resolver uses a trained-form coverage threshold (at least 80 occurrences according to its card). Current Android has no coverage/margin gate and pairs release-fixed ONNX hashes with a floating tokenizer. A calibrated resolver must pin tokenizer and coverage to the graph and evaluate improvement vs Reader baseline on both covered and held-out contrasts. Returning the dictionary default on abstention is not a passing contextual effect. Treat current Android model assets as distinct from the server's separately validated FP32 reference export.

Concrete safeguards on the Reader research branch: composed grave stays part of its author-marked word (347f36a), overrides are snapshotted across an entire prepared operation (10fb870), and accented words are never split to satisfy a remote character cap (ef83c9b). These are prepared-pipeline integrity improvements, not a Contextual Stress or Emotion Pacing capability.

The pinned source coverage receipt confirmed 140 observations for castle/lock (eligible, still misclassified) and 27 for flour/torment (below threshold, correctly abstains but baseline still misses one meaning). Retain both tests independently. The original service's confidence and training-frequency measurements cannot replace per-sense held-out acceptance.

Cache integrity: hashes include the effective parsed pronunciation dictionary when nonempty; no user text/override contents or revision go on the wire. Freeze the same snapshot for preparation, job retries and cache identity. Preserve prior files and no-rule cache identity; historical no-rule-format files predate provenance and cannot prove whether they were originally generated with custom overrides. Never auto-reuse those historical identities while effective rules are present. Editing comments or reordering unrelated single-word rules does not invalidate the known cache.
