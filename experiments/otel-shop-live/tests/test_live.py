"""Run from experiments/otel-shop-live: python3 -m unittest

Checks the live controller's decisions and the cost measures, on hand-built recordings,
so the logic is verified without Docker. The decision code is the same the follow-up uses.
"""

import os
import sys
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, ".."))
sys.path.insert(0, os.path.join(HERE, "..", "..", "otel-shop"))

from live import controller, costs
from otelshop.model import Channel, Observation, RecordSample, Recording, TARGET_GROUP


def rec(waiting, done, end=None):
    obs = [Observation(i * 10.0, "lag", v, Channel.INSIDE, group=TARGET_GROUP)
           for i, v in enumerate(waiting) if v is not None]
    return Recording("", obs, [RecordSample(i * 10.0, d) for i, d in enumerate(done)],
                     fault_end=(len(waiting) - 1) * 10.0 if end is None else end)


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


class Costs(unittest.TestCase):
    def test_a_backlog_that_clears(self):
        r = rec([0, 9000, 9000, 9000, 0, 0], RISING[:6])
        c = costs.costs(r, {"policy": "wait60", "decisions": [{"t": 30.0, "action": "add_workers"}]}, window_end=50.0)
        self.assertEqual(c["seconds_long"], 30.0)          # long readings t=10,20,30 span 20s, +10
        self.assertEqual(c["cleared_at"], 40.0)
        self.assertEqual(c["extra_worker_seconds"], 60.0)  # (50-30) * 3 workers

    def test_a_backlog_that_never_clears(self):
        r = rec([0] + [9000] * 5, RISING[:6])
        c = costs.costs(r, {"policy": "never", "decisions": []}, window_end=50.0)
        self.assertIsNone(c["cleared_at"])
        self.assertEqual(c["action"], "none")
        self.assertEqual(c["extra_worker_seconds"], 0.0)


if __name__ == "__main__":
    unittest.main()
