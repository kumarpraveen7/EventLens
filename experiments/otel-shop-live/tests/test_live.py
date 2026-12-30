"""Run from experiments/otel-shop-live: python3 -m unittest

Checks the live controller's decisions and the cost measures, on hand-built recordings,
so the logic is verified without Docker. The decision code is the same the follow-up uses.
"""

import json
import os
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, ".."))
sys.path.insert(0, os.path.join(HERE, "..", "..", "otel-shop"))

from live import controller, costs
import analyze
import fixed_gate
from otelshop import policies as P
from otelshop.model import Channel, Observation, RecordSample, Recording, TARGET_GROUP


def rec(waiting, done, end=None):
    obs = [Observation(i * 10.0, "lag", v, Channel.INSIDE, group=TARGET_GROUP)
           for i, v in enumerate(waiting) if v is not None]
    return Recording("", obs, [RecordSample(i * 10.0, d) for i, d in enumerate(done)],
                     fault_end=(len(waiting) - 1) * 10.0 if end is None else end)


def setUpModule():
    P.LAG_THRESHOLD, setUpModule.was = 400, P.LAG_THRESHOLD


def tearDownModule():
    P.LAG_THRESHOLD = setUpModule.was


BUSY_THEN_STUCK = [0, 10, 20, 30, 40] + [40] * 7     # a normal pace, then no progress
RISING = list(range(0, 120, 10))                      # keeps processing


class Decide(unittest.TestCase):
    def test_never(self):
        self.assertEqual(controller.decide("never", rec([9000] * 12, BUSY_THEN_STUCK)), (False, False))

    def test_at_once_fires_on_a_single_long_reading(self):
        self.assertEqual(controller.decide("at_once", rec([0, 9000], RISING[:2])), (True, False))

    def test_wait60_needs_a_full_minute_long(self):
        self.assertEqual(controller.decide("wait60", rec([9000] * 6, RISING[:6])), (False, False))
        self.assertEqual(controller.decide("wait60", rec([9000] * 8, RISING[:8])), (True, False))

    def test_gate_fires_when_stalled(self):
        self.assertEqual(controller.decide("gate", rec([0] * 5 + [9000] * 7, BUSY_THEN_STUCK)), (True, False))

    def test_gate_asks_when_progress_unknown(self):
        self.assertEqual(controller.decide("gate", rec([0] * 5 + [9000] * 7, [0, 10, 20, 30, 40])), (False, True))

    def test_gate_leaves_a_group_that_keeps_up(self):
        self.assertEqual(controller.decide("gate", rec([0] * 5 + [9000] * 7, RISING)), (False, False))


class QueueInParts(unittest.TestCase):
    """The queue has four parts; a reading is their total at one moment."""

    def file(self, moments, torn=False):
        lines = []
        for t, parts, done in moments:
            def pts(vals):
                return [{"timeUnixNano": str(int((1000 + t) * 1e9)), "asInt": str(v),
                         "attributes": [{"key": "group", "value": {"stringValue": TARGET_GROUP}},
                                        {"key": "partition", "value": {"intValue": str(i)}}]}
                        for i, v in enumerate(vals)]
            lines.append(json.dumps({"resourceMetrics": [{
                "resource": {"attributes": [{"key": "report.entry", "value": {"stringValue": "inside"}}]},
                "scopeMetrics": [{"metrics": [
                    {"name": controller.LAG, "gauge": {"dataPoints": pts(parts)}},
                    {"name": controller.OFFSET, "gauge": {"dataPoints": pts(done)}}]}]}]}))
        f = tempfile.NamedTemporaryFile("w", suffix=".json", delete=False)
        self.addCleanup(os.unlink, f.name)
        f.write("\n".join(lines) + ("\n" + lines[0][:50] if torn else "\n"))
        f.close()
        return f.name

    def test_parts_are_added_up(self):
        path = self.file([(0, [900, 900, 900, 5], [1, 2, 3, 4])])
        r = controller.recording_so_far(path, 1000, 1010)
        self.assertEqual([(o.t, o.value) for o in r.observations], [(0.0, 2705.0)])
        self.assertEqual(r.record[0].done, 10)

    def test_one_moment_is_not_three_readings(self):
        path = self.file([(0, [0] * 4, [1] * 4), (10, [9000] * 4, [1] * 4)])
        self.assertFalse(fixed_gate.long_queue(controller.recording_so_far(path, 1000, 1010), 10))

    def test_a_moment_with_a_part_missing_is_dropped(self):
        path = self.file([(0, [1] * 4, [1] * 4), (10, [1] * 3, [1] * 4)])
        self.assertEqual(len(controller.recording_so_far(path, 1000, 1010).observations), 1)

    def test_startup_and_a_half_written_line_are_ignored(self):
        path = self.file([(-90, [5] * 4, [1] * 4), (-10, [1] * 4, [1] * 4)], torn=True)
        self.assertEqual([o.t for o in controller.recording_so_far(path, 1000, 1010).observations], [-10.0])


class Capacity(unittest.TestCase):
    """100 messages handled each 10 s; what arrives on top of that decides."""

    def case(self, growth):
        return rec([0] * 3 + [500 + growth * i for i in range(8)], [100 * i for i in range(11)])

    def test_adds_workers_when_four_can_keep_up(self):
        self.assertEqual(controller.decide("capacity", self.case(200)), (True, False))

    def test_asks_when_even_four_are_not_enough(self):
        self.assertEqual(controller.decide("capacity", self.case(500)), (False, True))

    def test_leaves_a_long_queue_that_shrinks(self):
        self.assertEqual(controller.decide("capacity", self.case(-20)), (False, False))

    def test_asks_when_the_count_of_work_stops_coming(self):
        r = self.case(200)
        r.record = r.record[:1]
        self.assertEqual(controller.decide("capacity", r), (False, True))

    def test_a_busy_worker_losing_ground_is_seen(self):
        # Handles twice its early pace and still falls behind: the gate leaves it, this acts.
        done = [0, 50, 100, 150, 200, 300, 400, 500, 600, 700, 800, 900]
        r = rec([0] * 5 + [500 + 200 * i for i in range(7)], done)
        self.assertEqual(controller.decide("gate", r), (False, False))
        self.assertEqual(controller.decide("capacity", r), (True, False))


class Costs(unittest.TestCase):
    def test_a_backlog_that_clears(self):
        r = rec([0, 9000, 9000, 9000, 0, 0], RISING[:6])
        c = costs.costs(r, {"policy": "wait60", "decisions": [{"t": 30.0, "action": "add_workers"}]})
        self.assertEqual(c["seconds_long"], 30.0)           # three long readings
        self.assertEqual(c["cleared_at"], 40.0)
        self.assertEqual(c["extra_worker_seconds"], 810.0)  # (300-30) * 3 workers

    def test_a_backlog_that_never_clears(self):
        c = costs.costs(rec([0] + [9000] * 5, RISING[:6]), {"policy": "never", "decisions": []})
        self.assertIsNone(c["cleared_at"])
        self.assertTrue(c["still_waiting_at_end"])
        self.assertEqual((c["action"], c["extra_worker_seconds"]), ("none", 0.0))

    def test_only_the_common_window_counts(self):
        r = rec([9000] * 50, list(range(50)))
        for o, d in zip(r.observations, r.record):
            o.t -= 60.0
            d.t -= 60.0
        self.assertLessEqual(costs.seconds_long(r), 310.0)

    def test_worst_wait(self):
        # 100 messages arrive at t=10 and are done by t=30: that one waited 20 s.
        self.assertEqual(costs.worst_wait(rec([0, 100, 50, 0], [0, 0, 50, 100])), (20.0, False))


class MayItCount(unittest.TestCase):
    def run_with(self, before):
        r = rec([before] * 6 + [500] * 30, list(range(36)))
        for o in r.observations:
            o.t -= 60.0
        return r

    def test_healthy_start(self):
        self.assertEqual(costs.problems(self.run_with(0), [(-5, 1)], {}), [])

    def test_a_queue_left_from_the_last_run_is_refused(self):
        self.assertIn("already waiting", costs.problems(self.run_with(3000), [(-5, 1)], {})[0])

    def test_workers_that_never_joined_are_refused(self):
        log = {"policy": "at_once", "decisions": [{"t": 40, "action": "add_workers"}]}
        self.assertIn("never joined", costs.problems(self.run_with(0), [(-5, 1), (90, 1)], log)[0])
        self.assertEqual(costs.problems(self.run_with(0), [(-5, 1), (90, 4)], log), [])


class Outcomes(unittest.TestCase):
    def test_a_queue_that_was_never_long_did_not_recover(self):
        for long, cleared, want in (("0.0", "0.0", "never long"), ("40.0", "93.1", "recovered"), ("280.0", "", "still long")):
            self.assertEqual(analyze.outcome({"seconds_long": long, "cleared_at": cleared}), want)


class Scripts(unittest.TestCase):
    def test_every_run_puts_the_fault_settings_back_first(self):
        for name in ("run_live.sh", "run_clicks_live.sh"):
            text = open(os.path.join(HERE, "..", "scripts", name)).read()
            self.assertLess(text.index("checkout -q -- src/flagd"), text.index(" up -d "), name)


if __name__ == "__main__":
    unittest.main()
