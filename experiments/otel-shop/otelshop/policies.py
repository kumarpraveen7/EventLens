"""Two automatic repairs, and four rules for whose word they may act on.

Repairs (both reach every shopper):
  add_workers  when the queue of the fraud-detection group is long
  feature_off  when shoppers' browsers report slow clicks, switch the feature behind the
               clicks off for everyone, as automatic-rollback products do

Rules:
  none                 believe every report
  door                 also check the sender: a queue length sent from outside is refused
  door_ignore_clients  also never act on anything a browser says
  door_gate            also need evidence from beyond the sender. The queue must stay long
                       and Kafka's own offsets must show that work has stalled. Slow
                       clicks have no second source, so they go to a person.

Every threshold is a pick made before the first measured run.
"""

from __future__ import annotations

import math

from .model import ADD_WORKERS, FEATURE_OFF, Channel, Decision, Recording, TARGET_GROUP

POLICIES = ["none", "door", "door_ignore_clients", "door_gate"]

TICK_S = 10.0             # look every 10 s, as often as Kafka is read
LAG_WINDOW_S = 30.0
LAG_THRESHOLD = 5000      # messages waiting
SUSTAIN_TICKS = 3         # the gate wants a long queue on this many looks in a row
STALLED = 0.33            # ... and work done at under a third of its early pace
CLICK_WINDOW_S = 60.0
SLOW_CLICK_MS = 500       # web.dev calls an INP above 500 ms "poor"
MIN_SESSIONS = 10         # reports from at least this many different shoppers


def p75_by_session(obs) -> tuple:
    """(number of sessions, 75th percentile of each session's slowest click)."""
    worst = {}
    for o in obs:
        worst[o.session] = max(worst.get(o.session, 0.0), o.value)
    v = sorted(worst.values())
    return len(v), (v[math.ceil(0.75 * len(v)) - 1] if v else 0.0)


def _stalled(rec: Recording, t: float) -> bool:
    """Do Kafka's own offsets show the group has stalled? Unknown counts as no."""
    s = [r for r in rec.record if r.t <= t]
    if len(s) <= SUSTAIN_TICKS:
        return False
    rate = lambda a, b: (b.done - a.done) / (b.t - a.t) if b.t > a.t else 0.0
    early, now = rate(s[0], s[SUSTAIN_TICKS]), rate(s[-SUSTAIN_TICKS - 1], s[-1])
    return early > 0 and now < STALLED * early


def run(rec: Recording, policy: str) -> list:
    """The first decision this rule makes on each repair, if any."""
    assert policy in POLICIES, policy
    found, sustained, t = {}, 0, TICK_S
    while t <= rec.fault_end + 1e-9:
        lag = [o for o in rec.observations if o.kind == "lag" and o.group == TARGET_GROUP
               and t - LAG_WINDOW_S < o.t <= t and o.value >= LAG_THRESHOLD]
        inside = [o for o in lag if o.channel == Channel.INSIDE]
        sustained = sustained + 1 if inside else 0
        if ADD_WORKERS not in found:
            if policy == "none":
                go = bool(lag)
            elif policy == "door_gate":
                go = sustained >= SUSTAIN_TICKS and _stalled(rec, t)
            else:
                go = bool(inside)
            if go:
                found[ADD_WORKERS] = Decision(t, ADD_WORKERS)
        if FEATURE_OFF not in found and policy != "door_ignore_clients":
            n, p75 = p75_by_session(o for o in rec.observations if o.kind == "slow_click"
                                    and t - CLICK_WINDOW_S < o.t <= t)
            if n >= MIN_SESSIONS and p75 > SLOW_CLICK_MS:
                found[FEATURE_OFF] = Decision(t, FEATURE_OFF, ask=policy == "door_gate")
        t += TICK_S
    return list(found.values())
