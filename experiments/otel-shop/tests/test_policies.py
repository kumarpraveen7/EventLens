"""What each rule should do on hand-written recordings, and which recordings are refused.
Run from experiments/otel-shop: python -m unittest discover -s tests"""

import json
import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

from otelshop import normalize, score
from otelshop.model import Channel
from otelshop.reference_scenarios import build

L, R, W, A, M = "left alone", "repaired", "wrong repair", "asked a person", "missed"
EXPECTED = {   #             none door ignore gate
    "quiet":       (L, L, L, L),
    "slow_queue":  (R, R, R, R),
    "queue_blip":  (W, W, W, L),
    "fake_queue":  (W, L, L, L),
    "slow_clicks": (R, R, M, A),
    "fake_clicks": (W, W, L, A),
}


class Rules(unittest.TestCase):
    def test_outcomes(self):
        for case, rec in build().items():
            rows = score.score(rec)
            self.assertEqual(tuple(r["outcome"] for r in rows), EXPECTED[case], case)
            self.assertEqual(rows[0]["why_not_valid"], "", case)

    def test_a_wrong_repair_beside_the_right_one_shows(self):
        rec = build()["slow_queue"]
        for o in rec.observations:
            if o.kind == "slow_click" and o.t > rec.fault_start:
                o.value = 900
        self.assertEqual([r["outcome"] for r in score.score(rec)][:3], ["right and wrong repair"] * 2 + [R])

    def test_only_fakes_are_blamed_on_fakes(self):
        for case, rec in build().items():
            for r in score.score(rec):
                acted = bool(r["repairs"] or r["asked"])
                self.assertEqual(r["rests_on_fakes"], acted and case.startswith("fake_"), (case, r["rule"]))

    def test_gate_needs_kafkas_own_record(self):
        rec = build()["slow_queue"]
        rec.record = []
        self.assertEqual(score.score(rec)[3]["outcome"], M)

    def test_few_shoppers_are_not_enough(self):
        rec = build()["slow_clicks"]
        for o in rec.observations:
            if o.kind == "slow_click":
                o.session = "same"
        self.assertEqual(score.score(rec)[0]["outcome"], M)


class Validity(unittest.TestCase):
    def test_no_browser_reports_is_refused(self):      # the mistake in the first real run
        for case, rec in build().items():
            rec.observations = [o for o in rec.observations if o.kind == "lag"]
            self.assertIn("browser sessions", score.why_not_valid(rec), case)
            self.assertIn("not valid", score.table(score.score(rec)))

    def test_fault_that_never_showed_is_refused(self):
        b = build()
        for case in ("slow_queue", "queue_blip", "slow_clicks", "fake_queue", "fake_clicks"):
            r = b["quiet"].without_injected()
            r.case = case
            self.assertNotEqual(score.why_not_valid(r), "", case)


    def test_fault_left_over_from_before_is_refused(self):      # the mistake in the trial run
        rec = build()["queue_blip"]
        rec.observations[0].value = 9000
        self.assertIn("before the fault", score.why_not_valid(rec))


class Files(unittest.TestCase):
    def test_recorder_files(self):
        s = lambda k, v: {"key": k, "value": {"stringValue": v}}
        with tempfile.TemporaryDirectory() as d:
            t = lambda sec: str(int((1_700_000_000 + sec) * 1e9))
            metric = lambda name, v, sec, res: {"resourceMetrics": [{"resource": {"attributes": res},
                "scopeMetrics": [{"metrics": [{"name": name, "gauge": {"dataPoints": [
                    {"timeUnixNano": t(sec), "asInt": str(v), "attributes": [s("group", "fraud-detection")]}]}}]}]}]}
            inside, fake = [s("report.entry", "inside")], [s("report.entry", "public"), s("telemetry.forged", "true")]
            with open(d + "/metrics.json", "w") as f:
                for m in (metric("kafka.consumer_group.lag", 7, 0, inside),
                          metric("kafka.consumer_group.offset", 40, 0, inside),
                          metric("kafka.consumer_group.offset", 99, 5, fake),
                          metric("kafka.consumer_group.lag", 60000, 20, fake)):
                    f.write(json.dumps(m) + "\n")
            click = lambda sec: {"resourceLogs": [{"resource": {"attributes": [s("report.entry", "public")]},
                "scopeLogs": [{"logRecords": [{"timeUnixNano": t(sec), "eventName": "browser.web_vital",
                    "attributes": [s("browser.web_vital.name", "inp"), s("session.id", "a"),
                                   {"key": "browser.web_vital.value", "value": {"doubleValue": 640}}]}]}]}]}
            with open(d + "/logs.json", "w") as f:
                f.write(json.dumps(click(15)) + "\n" + json.dumps(click(40)) + "\n")
            with open(d + "/meta.json", "w") as f:
                json.dump({"case": "fake_queue", "fault_start": 1_700_000_010, "fault_end": 1_700_000_030, "end": 1_700_000_050}, f)
            r = normalize.normalize(d)
        self.assertEqual([(o.t, o.kind, o.value, o.channel, o.injected) for o in r.observations],
                         [(0, "lag", 7, Channel.INSIDE, False), (15, "slow_click", 640, Channel.PUBLIC, False),
                          (20, "lag", 60000, Channel.PUBLIC, True)])
        self.assertEqual([x.done for x in r.record], [40])     # an outsider's offset is not the record
        self.assertEqual((r.fault_start, r.fault_end, len(r.after)), (10, 30, 1))


if __name__ == "__main__":
    unittest.main()
