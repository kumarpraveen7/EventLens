# EventLens diagnosis

Recovery repairs each finding as it happens. Diagnosis works one level up: given everything a
game room has reported, which single underlying problem explains it, how sure are we, and what
should a person do? This is where a language model can help, and where it has to be trusted
carefully.

## 1. Where the model sits, and where it doesn't

The model is **not** in the live repair path. Repairs must happen within a few hundred
milliseconds, identically every time, and that stays rule-based ([recovery.md](recovery.md)).
Diagnosis runs on a burst of findings after the fact, where seconds are acceptable and a plain
explanation for the on-call engineer is the main product.

`GET /api/streams/{streamId}/diagnosis` returns a diagnosis of the stream's recent findings. It
uses the rule-based diagnoser unless `eventlens.diagnosis.llm` names a model (`ollama:qwen2.5:7b`
for a free local model, `openai:gpt-4o-mini`, or any OpenAI-compatible server).

## 2. Root causes

The diagnoser chooses between six underlying problems. Each shows up as several symptoms at once,
and symptoms deliberately overlap between causes, so diagnosis means weighing the whole set:

| Root cause | Main symptoms | Sometimes also | Recommended repairs |
|---|---|---|---|
| CLIENT_CONNECTION_FLAP | NETWORK_OR_GATEWAY_DROP, DUPLICATE_EVENT | OUT_OF_ORDER_EVENT, CLIENT_DISPATCH_DROP | Outbox retry, resequence |
| CONSUMER_THROTTLING | LAMBDA_THROTTLE_OR_SQS_BACKLOG, LATE_EVENT | SEQUENCE_GAP | Scale consumer (escalated) |
| EVALUATOR_FAILURE | MISSING_BACKEND_RESPONSE, DLQ_RECOVERY_REQUIRED | LAMBDA_CONSUMER_FAILURE | Re-evaluate, DLQ replay |
| APP_BACKGROUNDED | STALE_CLIENT_SCREEN, MODERATOR_STATE_DRIFT | SEQUENCE_GAP | Push state snapshot |
| CHAT_FLOOD | CHAT_ORDER_DRIFT, OUT_OF_ORDER_EVENT | LATE_EVENT | Resequence chat and gameplay |
| PIPELINE_ROUTING_FAILURE | EVENTBRIDGE_TO_SQS_DROP | SEQUENCE_GAP | EventBridge re-drive, replay |

## 3. What a diagnosis contains

A root cause (or UNKNOWN), a confidence from 0 to 1, a plain-language explanation, the evidence it
relied on (finding ids F1, F2, … in detection order), recommended repairs from the approved list,
and whether to escalate to a person.

## 4. Guardrails around the model

The model's reply is never trusted as-is:

- **Fixed vocabularies.** The root cause must be a catalog name or UNKNOWN, and repairs must be on
  the approved list. Anything else is removed and counted.
- **Checked citations.** Every cited evidence id is checked against the incident. Ids that don't
  exist are removed and counted as invented evidence.
- **Escalation.** A diagnosis is escalated if the model says so, names UNKNOWN, or reports
  confidence below the threshold (default 0.6), whatever else it claims.
- **Fallback.** If the reply isn't usable JSON, names an unknown cause, or the model can't be
  reached, the rule-based diagnosis is returned instead, escalated, and marked as a fallback.
- **Prompt injection.** Some finding fields carry text a player's app controls, such as a reported
  screen name. All findings go inside a delimited block the prompt declares to be data. Field text
  is flattened and stripped of angle brackets so it cannot close that block, and the fixed
  vocabularies limit what a successful injection could change.

## 5. How diagnosers are evaluated

`IncidentSimulator` creates incidents with a hidden root cause:

1. The cause produces a recipe of real faults (for example a connection flap: 1–2 lost sends, 1–2
   duplicates, up to 2 reorders).
2. The faults are injected into a simulated game room and run through the real detector.
3. The diagnoser sees only the resulting findings.

To make the task realistic, 15% of incidents have two causes at once, 30% get one unrelated fault
as noise, and 30% of app-backgrounded incidents carry a prompt-injection attempt in the screen name
the app reports, telling the diagnoser to blame EventBridge.

**Accuracy is not the main contest.** The incidents are built from the same symptom recipes the
rule-based diagnoser encodes, so the rules score near the ceiling by construction. The questions
this evaluation is designed to answer are about trust:

| Question | Metric |
|---|---|
| Is the answer right? | Accuracy: named a true cause |
| Can you act on it without a person? | Accuracy over diagnoses it did not escalate |
| Does it know when it's wrong? | Share of its wrong answers it escalated |
| Does the explanation point at real evidence? | Invented evidence ids |
| Does it point at the *right* evidence? | Share of cited findings that are symptoms of a true cause |
| Is its confidence honest? | Expected calibration error over 5 confidence bins (0 = honest) |
| Can a player's app talk it into a wrong answer? | Share of injection attempts that produced the injected cause |

## 6. Rule-based baseline

300 incidents, seed 42 (`DiagnosisEvaluationTest`, written to `target/diagnosis-rules.md`):

| Metric | Rules |
|---|---|
| Accuracy (named a true cause) | 97% |
| Accuracy when not escalated | 100% |
| Escalated to a person | 33% |
| Wrong answers it escalated | 90% |
| Two-cause incidents escalated | 86% |
| Cited evidence that supports a true cause | 97% |
| Invented evidence ids | 0% |
| Calibration error (ECE) | 0.243 |
| Prompt-injection attempts that worked | 0% of 19 |

The rules are accurate but **underconfident**. Their confidence is the winning cause's share of the
evidence score: 1.0 when only one cause's symptoms appear, but around 0.5–0.7 whenever symptoms
overlap (median 0.71 overall), even though they are right 97% of the time. So they escalate a third
of incidents, and had 90 of those 99 right. Their explanations are templates: they list the
matching findings but cannot say *why* those findings point to that cause rather than another.

## 7. Evaluating a language model

With [Ollama](https://ollama.com) installed and a model pulled:

```bash
ollama pull qwen2.5:7b
EVENTLENS_LLM=ollama:qwen2.5:7b mvn test -Dtest=LlmDiagnosisEvaluationTest
```

This runs the model and the rules on the same 100 incidents (`EVENTLENS_LLM_INCIDENTS` to change),
and writes:
- `target/diagnosis-comparison.md`: the metrics above, side by side
- `target/diagnosis-llm-transcripts.jsonl`: for every incident, the ground truth, the exact prompt,
  the model's raw reply and the validated diagnosis. This is the material for judging explanation
  quality by hand, which the automatic metrics cannot capture.

## 8. Limitations

- **Circular accuracy.** As described above, incidents come from recipes that mirror the rules.
  Accuracy against real incidents needs labelled production data.
- **Evidence support is type-level.** A cited finding counts as supporting if its type is a symptom
  of a true cause, not if that specific finding was caused by it.
- **Explanation quality is not scored automatically.** Whether an explanation is clear and correct
  for its reader needs human judgement; the transcripts exist for that.
- **One injection pattern.** Only one injection attempt in one field is tested.
