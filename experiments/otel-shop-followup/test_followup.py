"""Run from this folder: python3 -m unittest"""

import unittest

from recheck import wait
import fixed_gate
import recheck_clicks
from otelshop.model import Channel, Observation, RecordSample, Recording, TARGET_GROUP


def queue(waiting, done):
    lag = [Observation(i * 10.0, "lag", v, Channel.INSIDE, group=TARGET_GROUP) for i, v in enumerate(waiting) if v is not None]
    return Recording("", lag, [RecordSample(i * 10.0, d) for i, d in enumerate(done)],
                     fault_end=(len(waiting) - 1) * 10.0)


BUSY = [0, 10, 20, 30, 40]                          # a normal pace, then nothing more
STUCK = BUSY + [40] * 7


class FixedGate(unittest.TestCase):
    def test_acts_on_a_queue_that_stays_long_and_stalls(self):
        self.assertEqual(fixed_gate.run(queue([0] * 5 + [9000] * 7, STUCK)), (70.0, None))

    def test_one_long_reading_is_not_three(self):
        self.assertEqual(fixed_gate.run(queue([0] * 5 + [9000] + [0] * 6, STUCK)), (None, None))

    def test_leaves_a_group_that_keeps_working(self):
        self.assertEqual(fixed_gate.run(queue([0] * 5 + [9000] * 7, range(0, 120, 10))), (None, None))

    def test_asks_when_progress_is_out_of_date(self):
        self.assertEqual(fixed_gate.run(queue([0] * 5 + [9000] * 7, BUSY)), (None, 70.0))

    def test_asks_when_there_is_no_normal_pace(self):
        self.assertEqual(fixed_gate.run(queue([0] * 5 + [9000] * 7, [0] * 12)), (None, 70.0))

    def test_missing_queue_readings_break_the_row(self):
        self.assertEqual(fixed_gate.run(queue([0] * 5 + [9000, 9000, None, None, 9000, 9000, 9000], STUCK)), (110.0, None))


class Waiting(unittest.TestCase):
    def test_queue(self):
        r = queue([0, 9000, 9000, 9000, 9000, 0], [])
        self.assertEqual((wait(r, 0), wait(r, 30), wait(r, 40)), (10.0, 40.0, None))

    def test_clicks_need_the_whole_wait_without_a_break(self):
        slow = [Observation(float(t), "slow_click", 900, Channel.PUBLIC, session=str(t)) for t in range(5, 45)]
        r = Recording("", slow, fault_end=200.0)
        # 10 sessions by t=20; the last 10 slow ones are still in view at t=90
        self.assertEqual((recheck_clicks.wait(r, 0), recheck_clicks.wait(r, 70), recheck_clicks.wait(r, 80)), (20.0, 90.0, None))


if __name__ == "__main__":
    unittest.main()
