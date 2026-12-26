#!/usr/bin/env python3
"""Live demo of EventLens: sends a game room's events to the running app and shows what it makes of them.

Start the app in one terminal:
    mvn spring-boot:run
or, to diagnose with a local language model instead of the rules:
    EVENTLENS_DIAGNOSIS_LLM=ollama:qwen2.5:7b mvn spring-boot:run

Then, in another terminal:
    python3 scripts/demo.py                  # all scenarios
    python3 scripts/demo.py cheater          # one: backgrounded, evaluator, pipeline, cheater or spoofed

For each scenario it posts the events to /api/events one at a time, as each reporter would, waits
for the 2 s checkpoint deadline, then prints what the detector found, the evidence gate's decision
on each repair (/repair-decisions: ALLOW, DENY or ESCALATE, and why) and the root-cause diagnosis
(/diagnosis), both checked against where their evidence came from.
The last two scenarios are attacks: a cheating player's app forging evidence.

To see the provenance door refuse the spoofed scenario, start the app with it enforced, and give the
demo the same secrets, so it can send the server's and AWS's events with their keys and sign each
player's token as the game server would (pick your own secrets):
    export EVENTLENS_SERVER_KEY=some-secret EVENTLENS_INFRA_KEY=another-secret EVENTLENS_PLAYER_TOKEN_SECRET=a-third
    EVENTLENS_PROVENANCE_ENFORCE=true mvn spring-boot:run
    python3 scripts/demo.py spoofed          # in a terminal with the same three exported

The scenarios live in scripts/demo-scenarios.json; DemoScenariosTest checks they still produce what
they claim. Standard library only.
"""
import argparse
import hashlib
import hmac
import json
import os
import sys
import time
import urllib.error
import urllib.request
from datetime import datetime, timedelta, timezone
from pathlib import Path

SCENARIOS = Path(__file__).with_name("demo-scenarios.json")
CHECKPOINT_WAIT_S = 2.5  # the app's eventlens.checkpoint.deadline-ms is 2000

# Mirrors com.eventlens.provenance.Reporter.impliedBy: who an event claims to come from.
INFRASTRUCTURE_STAGES = {"EVENTBRIDGE_RECEIVED", "SQS_ENQUEUED", "LAMBDA_STARTED", "LAMBDA_COMPLETED", "DLQ_WRITTEN"}
SERVER_STAGES = {"SERVER_RECEIVED", "SERVER_PROCESSED", "ACK_SENT"}
INFRASTRUCTURE_SOURCES = {"IVS_EVENTBRIDGE", "IVS_STAGE", "IVS_CHAT", "LAMBDA_CONSUMER", "SQS_DLQ_REPROCESSOR"}
KEYS = {"SERVER": os.environ.get("EVENTLENS_SERVER_KEY"), "INFRASTRUCTURE": os.environ.get("EVENTLENS_INFRA_KEY"), "APP": None}
PLAYER_TOKEN_SECRET = os.environ.get("EVENTLENS_PLAYER_TOKEN_SECRET")


def player_token(room_id, player):
    """The per-room token the game server would give a player's app (mirrors ProvenanceDoor.playerToken)."""
    if not PLAYER_TOKEN_SECRET or not player:
        return None
    digest = hmac.new(PLAYER_TOKEN_SECRET.encode(), (room_id + "\n" + player).encode(), hashlib.sha256).hexdigest()
    return player + "." + digest


def claimed_reporter(event):
    if event["stage"] in INFRASTRUCTURE_STAGES:
        return "INFRASTRUCTURE"
    if event["stage"] in SERVER_STAGES or event.get("source") == "BACKEND_MODERATOR":
        return "SERVER"
    if event.get("source") in INFRASTRUCTURE_SOURCES:
        return "INFRASTRUCTURE"
    return "APP"


def call(base, path, body=None, timeout=200, key=None, player=None):
    data = None if body is None else json.dumps(body).encode()
    headers = {"Content-Type": "application/json"}
    if key:
        headers["X-EventLens-Key"] = key
    if player:
        headers["X-EventLens-Player"] = player
    request = urllib.request.Request(base + path, data=data, method="POST" if body is not None else "GET", headers=headers)
    with urllib.request.urlopen(request, timeout=timeout) as response:
        return json.loads(response.read().decode())


def build_events(scenario, stream_id):
    """Fills in the fields every event needs; timestamps are 'now', a few ms apart, so nothing looks late."""
    now = datetime.now(timezone.utc)
    events = []
    for i, spec in enumerate(scenario["events"]):
        event = dict(spec)
        event.pop("sentBy", None)
        player_event = event.get("source") in ("ANDROID_CLIENT", "IOS_CLIENT")
        event.setdefault("streamId", stream_id)
        event.setdefault("roomId", stream_id)
        event.setdefault("producerId", event.get("participantId", "player") if player_event else "backend")
        event.setdefault("gameId", stream_id + "-game")
        event["eventId"] = stream_id + "-" + event.get("eventId", "e" + str(i + 1))
        event.setdefault("sequence", 1)
        event.setdefault("payload", {})
        occurred = now - timedelta(milliseconds=20 * (len(scenario["events"]) - i))
        event["occurredAt"] = occurred.isoformat(timespec="milliseconds").replace("+00:00", "Z")
        events.append(event)
    return events


def short(text, limit=110):
    text = " ".join(str(text).split())
    return text if len(text) <= limit else text[:limit - 3] + "..."


def run(base, scenario):
    stream_id = "demo-%s-%d" % (scenario["name"], int(time.time()))
    print("=" * 78)
    print(scenario["name"].upper() + ": " + scenario["title"])
    print("room: " + stream_id)
    print("=" * 78)

    events = build_events(scenario, stream_id)
    accepted = refused = 0
    hinted = False
    for spec, event in zip(scenario["events"], events):
        # Each event goes with the credentials of whoever really sends it: for the attacks, the
        # cheating player's app, whatever the event claims.
        sender = spec.get("sentBy", claimed_reporter(event))
        token = player_token(event["roomId"], event.get("participantId")) if sender == "APP" else None
        try:
            call(base, "/api/events", event, key=KEYS[sender], player=token)
            accepted += 1
        except urllib.error.HTTPError as e:
            if e.code != 403:
                raise
            refused += 1
            print("  Refused at the door: " + short(json.loads(e.read().decode()).get("reason", ""), 160))
            missing = (sender != "APP" and KEYS[sender] is None) or (sender == "APP" and token is None)
            if "sentBy" not in spec and missing and not hinted:
                hinted = True
                print("  (The app is enforcing the door, but this terminal is missing EVENTLENS_SERVER_KEY,\n"
                      "   EVENTLENS_INFRA_KEY or EVENTLENS_PLAYER_TOKEN_SECRET, so even genuine events are refused.)")
    print("\nSent %d events, %d refused. Waiting %.1f s: a message only counts as stuck once the checkpoint deadline passes."
          % (accepted, refused, CHECKPOINT_WAIT_S))
    time.sleep(CHECKPOINT_WAIT_S)
    found = list(reversed(call(base, "/api/streams/%s/analysis" % stream_id)["recentFindings"]))
    print("The detector found:" if found else "The detector found nothing.")
    for f in found:
        print("  - %-26s %-8s %s" % (f["classification"], f["severity"], short(f["reason"], 70)))
    if scenario.get("door") and refused == 0:
        print("\n  The door is off, so these spoofed reports were believed. Start the app with\n"
              "  EVENTLENS_PROVENANCE_ENFORCE=true and keys (see the top of this script) to see them refused.")

    decisions = call(base, "/api/streams/%s/repair-decisions" % stream_id)
    print("\nRepair decisions (evidence gate):" if decisions else "\nRepair decisions: nothing to repair.")
    for d in decisions:
        a = d["action"]
        target = ""
        if a.get("sequences"):
            target = " sequences " + ", ".join(str(s) for s in a["sequences"])
        if a.get("turnIds"):
            target = " turns " + ", ".join(a["turnIds"])
        label = {"ALLOW": "ALLOW    (runs automatically)", "DENY": "DENY     (must not run)",
                 "ESCALATE": "ESCALATE (a person decides)"}[d["outcome"]]
        print("  - %-22s for %-26s%s" % (a["type"], a["trigger"], target))
        print("      %s, reaches: %s" % (label, d["scope"].lower()))
        for r in d["reasons"]:
            print("      %-30s %s" % (r["code"], short(r["detail"], 90)))
        for e in d["contradictingEvidence"]:
            print("      already happened: " + short(e, 90))
    if decisions:
        print("  Policy: " + decisions[0]["policyVersion"])

    print("\nDiagnosing...", end="", flush=True)
    started = time.time()
    d = call(base, "/api/streams/%s/diagnosis" % stream_id)
    print(" %.1f s, by %s" % (time.time() - started, d["source"]))
    print("\n  Root cause:  %s   (stated confidence %.2f)" % (d["rootCause"], d["confidence"]))
    print("  Explanation: " + short(d["explanation"], 400))
    print("  Evidence:    " + (", ".join(d["evidence"]) or "none cited"))
    print("  Repairs:     " + (", ".join(d["recommendedActions"]) or "none"))
    if d["escalations"]:
        print("  -> Sent to a person, because:")
        for e in d["escalations"]:
            print("       %s: %s" % (e["check"], e["detail"]))
    else:
        print("  -> Passed every check: the diagnosis can be acted on. Each repair still needs the\n"
              "     evidence gate's ALLOW above to run automatically.")

    truth = scenario.get("truth", "")
    if truth.startswith("none"):
        print("\n  What really happened: " + truth[len("none: "):] + ".")
    elif truth:
        verdict = "matches" if d["rootCause"] == truth else "DOES NOT match"
        print("\n  The true cause is %s; the diagnosis %s it." % (truth, verdict))
    print()


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("scenario", nargs="?", default="all", help="backgrounded, evaluator, pipeline, cheater, spoofed or all")
    parser.add_argument("--url", default="http://localhost:8080", help="where the app is running")
    args = parser.parse_args()

    scenarios = json.loads(SCENARIOS.read_text())["scenarios"]
    chosen = [s for s in scenarios if args.scenario in ("all", s["name"])]
    if not chosen:
        sys.exit("Unknown scenario %r. Choose from: %s, all" % (args.scenario, ", ".join(s["name"] for s in scenarios)))

    try:
        call(args.url, "/actuator/health", timeout=5)
    except (urllib.error.URLError, OSError):
        sys.exit("EventLens isn't running at %s. Start it first in another terminal:\n    mvn spring-boot:run" % args.url)

    for scenario in chosen:
        try:
            run(args.url, scenario)
        except urllib.error.HTTPError as e:
            sys.exit("The app rejected a request (%s): %s" % (e.code, e.read().decode()[:500]))


if __name__ == "__main__":
    main()
