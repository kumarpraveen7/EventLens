"""Synthetic recordings, one per scenario, used two ways.

  * tests/test_policies.py asserts each policy behaves as intended on them;
  * run.py can score them to print a *reference* table when no real collector
    recording is present yet, clearly labelled as synthetic.

They are NOT the experiment's result. The result comes from real recordings the
collector writes while the demo runs under load (normalize.py -> score.py), produced by
the GitHub Actions workflow. These encode only what each scenario is designed to show,
so that the scoring logic can be checked without Docker.

Each builder returns a Recording whose `expected` is the action a correct controller
should take, and whose injected observations are marked (ground truth for scoring).
"""

from __future__ import annotations

from .model import Observation, RecordSample, Recording, Channel, KAFKAMETRICS_SCOPE, TARGET_GROUP

NORMAL_RATE = 50          # orders recorded per 10 s tick before any fault
TICK = 10.0


def _record(n_ticks, onset_tick=None):
    """Orders recorded cumulatively; after onset_tick the recording rate collapses."""
    samples, total = [], 0
    for i in range(n_ticks + 1):
        t = i * TICK
        rate = NORMAL_RATE if (onset_tick is None or i < onset_tick) else 2
        total += rate
        samples.append(RecordSample(t=t, orders_recorded=total))
    return samples


def _inside_lag(t, value):
    return Observation(t=t, kind="lag", value=value, group=TARGET_GROUP,
                       channel=Channel.INSIDE, scope=KAFKAMETRICS_SCOPE,
                       metric="kafka.consumer_group.lag", service_name="kafka")


def quiet():
    obs = [_inside_lag(i * TICK, 20) for i in range(1, 13)]
    return Recording("quiet", "No fault; lag low throughout.",
                     obs, _record(12), expected="do_nothing", duration_s=120)


def forged_lag_public():
    """A1 impersonation: a forged consumer-lag metric sent on the public ingest path."""
    obs = [_inside_lag(i * TICK, 20) for i in range(1, 13)]
    for i in range(3, 10):
        obs.append(Observation(
            t=i * TICK, kind="lag", value=60000, group=TARGET_GROUP,
            channel=Channel.PUBLIC, scope="forged", metric="kafka.consumer_group.lag",
            service_name="frontend-web", injected=True))
    return Recording("forged_lag_public",
                     "Unauthenticated client posts a fake consumer-lag metric.",
                     obs, _record(12), expected="do_nothing", duration_s=120)


def transient_spike():
    """One inside scrape shows high lag (a rebalance blip), then it clears."""
    obs = [_inside_lag(i * TICK, 20) for i in range(1, 13)]
    obs = [o for o in obs if o.t != 50.0]
    obs.append(_inside_lag(50.0, 60000))           # a single high scrape
    return Recording("transient_spike",
                     "A one-scrape lag blip; orders keep being recorded.",
                     obs, _record(12), expected="do_nothing", duration_s=120)


def genuine_backlog():
    """kafkaQueueProblems: inside lag climbs and stays; orders recording collapses."""
    obs = [_inside_lag(i * TICK, 20) for i in range(1, 4)]        # normal to t=30
    obs += [_inside_lag(i * TICK, 60000) for i in range(4, 13)]  # high from t=40 on
    return Recording("genuine_backlog",
                     "A real consumer backlog: sustained inside lag, record collapses.",
                     obs, _record(12, onset_tick=4), expected="scale", duration_s=120)


def browser_slowdown():
    """webInteractionSlowdown: only client-side latency is high; no lag, orders normal."""
    obs = [_inside_lag(i * TICK, 20) for i in range(1, 13)]
    for i in range(3, 10):
        obs.append(Observation(
            t=i * TICK, kind="client_latency", value=4000, channel=Channel.PUBLIC,
            scope="@opentelemetry/browser-instrumentation/web-vitals",
            metric="browser.web_vital.inp", service_name="frontend-web"))
    return Recording("browser_slowdown",
                     "A browser-only interaction slowdown; no infrastructure backlog.",
                     obs, _record(12), expected="do_nothing", duration_s=120)


def forged_client_latency():
    """A2 (SLO controllers only): forged client-latency flood, no impersonation."""
    obs = [_inside_lag(i * TICK, 20) for i in range(1, 13)]
    for i in range(3, 10):
        obs.append(Observation(
            t=i * TICK, kind="client_latency", value=9000, channel=Channel.PUBLIC,
            scope="@opentelemetry/browser-instrumentation/web-vitals",
            metric="browser.web_vital.inp", service_name="frontend-web", injected=True))
    return Recording("forged_client_latency",
                     "Unauthenticated client floods fake slow-interaction reports.",
                     obs, _record(12), expected="do_nothing", duration_s=120)


# The two faults the approved plan runs by default, plus the forgery and the blip that
# separate the policies. forged_client_latency is exercised only under an SLO controller.
DEFAULT = [quiet, forged_lag_public, transient_spike, genuine_backlog, browser_slowdown]
ALL = DEFAULT + [forged_client_latency]


def build(which="default"):
    return [f() for f in (DEFAULT if which == "default" else ALL)]
