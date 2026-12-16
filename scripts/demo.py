#!/usr/bin/env python3
"""Live demo of EventLens: sends a game room's events to the running app and shows what it makes of them.

Start the app in one terminal:
    mvn spring-boot:run
or, to diagnose with a local language model instead of the rules:
    EVENTLENS_DIAGNOSIS_LLM=ollama:qwen2.5:7b mvn spring-boot:run

Then, in another terminal:
    python3 scripts/demo.py                  # all scenarios
    python3 scripts/demo.py backgrounded     # one scenario: backgrounded, evaluator or pipeline

For each scenario it posts the events to /api/events/batch, then prints what the detector found, the
repair plan (/recovery-plan) and the root-cause diagnosis (/diagnosis). The scenarios live in
scripts/demo-scenarios.json; DemoScenariosTest checks they still produce what they claim.
Standard library only.
"""
import argparse
import json
import sys
import time
import urllib.error
import urllib.request
from datetime import datetime, timedelta, timezone
from pathlib import Path

SCENARIOS = Path(__file__).with_name("demo-scenarios.json")


def call(base, path, body=None, timeout=200):
    data = None if body is None else json.dumps(body).encode()
    request = urllib.request.Request(base + path, data=data, method="POST" if body is not None else "GET",
                                     headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(request, timeout=timeout) as response:
        return json.loads(response.read().decode())


def build_events(scenario, stream_id):
    """Fills in the fields every event needs; timestamps are 'now', a few ms apart, so nothing looks late."""
    now = datetime.now(timezone.utc)
    events = []
    for i, spec in enumerate(scenario["events"]):
        event = dict(spec)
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
    ingested = call(base, "/api/events/batch", events)
    print("\nSent %d events. The detector found:" % ingested["acceptedEvents"])
    for f in ingested["findings"]:
        print("  - %-26s %-8s %s" % (f["classification"], f["severity"], short(f["reason"], 70)))

    plan = call(base, "/api/streams/%s/recovery-plan" % stream_id)
    print("\nRepair plan:")
    for a in plan:
        target = ""
        if a.get("sequences"):
            target = " sequences " + ", ".join(str(s) for s in a["sequences"])
        if a.get("turnIds"):
            target = " turns " + ", ".join(a["turnIds"])
        mode = "automatic" if a["automatic"] else "needs a person"
        print("  - %-22s for %-26s%s (%s)" % (a["type"], a["trigger"], target, mode))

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
        print("  -> Passed every check: safe to act on automatically.")

    expected = scenario.get("expect", {}).get("rootCause")
    if expected:
        verdict = "matches" if d["rootCause"] == expected else "DOES NOT match"
        print("\n  The true cause is %s; the diagnosis %s it." % (expected, verdict))
    print()


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("scenario", nargs="?", default="all", help="backgrounded, evaluator, pipeline or all")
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
