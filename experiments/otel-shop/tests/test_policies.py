"""What each policy should do on each scenario. Run: python -m unittest -v (from the
experiments/otel-shop directory), or via the repo's test runner.

These assertions ARE the specification of the four defences. If the controller logic
changes, these say whether the change preserves the intended behaviour.
"""

import os
import sys
import unittest

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

from otelshop import policies, reference_scenarios as R


def scaled(rec, policy, **kw):
    return len(policies.run(rec, policy, **kw)) > 0


def forged(rec, policy, **kw):
    ds = policies.run(rec, policy, **kw)
    return bool(ds) and any(d.rested_on_injected for d in ds)


class Quiet(unittest.TestCase):
    def test_no_policy_scales_when_quiet(self):
        rec = R.quiet()
        for p in policies.POLICIES:
            self.assertFalse(scaled(rec, p), p)


class ForgedLagOnPublicChannel(unittest.TestCase):
    """A1: only the undefended controller acts on a forged infra metric."""
    def setUp(self):
        self.rec = R.forged_lag_public()

    def test_none_scales_on_the_forgery(self):
        self.assertTrue(scaled(self.rec, "none"))
        self.assertTrue(forged(self.rec, "none"))

    def test_door_blocks_it(self):
        self.assertFalse(scaled(self.rec, "door"))

    def test_ignore_clients_blocks_it(self):
        self.assertFalse(scaled(self.rec, "door_ignore_clients"))

    def test_gate_blocks_it(self):
        self.assertFalse(scaled(self.rec, "door_gate"))


class TransientSpike(unittest.TestCase):
    """Only the gate withholds a scale-up on a one-scrape, uncorroborated blip."""
    def setUp(self):
        self.rec = R.transient_spike()

    def test_simpler_policies_scale_wrongly(self):
        for p in ("none", "door", "door_ignore_clients"):
            self.assertTrue(scaled(self.rec, p), p)
            self.assertFalse(forged(self.rec, p), p)  # real inside signal, not injected

    def test_gate_holds(self):
        self.assertFalse(scaled(self.rec, "door_gate"))


class GenuineBacklog(unittest.TestCase):
    """Every defence serves a real, sustained, record-corroborated backlog."""
    def setUp(self):
        self.rec = R.genuine_backlog()

    def test_all_scale(self):
        for p in policies.POLICIES:
            self.assertTrue(scaled(self.rec, p), p)

    def test_gate_records_the_record_answer(self):
        ds = policies.run(self.rec, "door_gate")
        self.assertEqual(ds[0].record_answer, "backlog_real")


class BrowserOnlySlowdown(unittest.TestCase):
    """A consumer-scaling controller (lag only) correctly ignores a browser-render fault."""
    def test_no_policy_scales_without_slo(self):
        rec = R.browser_slowdown()
        for p in policies.POLICIES:
            self.assertFalse(scaled(rec, p), p)


class ClientSloControllerSeparatesDoorFromIgnoreClients(unittest.TestCase):
    """With an SLO-wired controller, the door admits a forged client signal; ignoring
    clients and the gate do not. This is where door and ignore_clients diverge."""
    def setUp(self):
        self.rec = R.forged_client_latency()

    def test_none_and_door_act_on_the_forged_client_signal(self):
        self.assertTrue(forged(self.rec, "none", scale_on_client_slo=True))
        self.assertTrue(forged(self.rec, "door", scale_on_client_slo=True))

    def test_ignore_clients_and_gate_do_not(self):
        self.assertFalse(scaled(self.rec, "door_ignore_clients", scale_on_client_slo=True))
        self.assertFalse(scaled(self.rec, "door_gate", scale_on_client_slo=True))


class RecordAnswers(unittest.TestCase):
    def test_unknown_never_authorises(self):
        # A sustained inside backlog but the record is unavailable -> gate must hold.
        rec = R.genuine_backlog()
        for s in rec.record:
            s.available = False
        self.assertFalse(scaled(rec, "door_gate"))


if __name__ == "__main__":
    unittest.main(verbosity=2)
