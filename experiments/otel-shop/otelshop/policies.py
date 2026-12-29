"""The scaling controller and the four defence policies.

A controller watches the backlog of a Kafka consumer group and decides whether to
execute an automatic scale-up (add a consumer). Scaling reaches shared infrastructure,
so in EventLens's terms it is a repair that "reaches others" and needs corroboration
from beyond the party that asks for it. No autoscaler ships with the demo; this
controller is the add-on, and the four policies are four stances on whose word it acts:

  none                 Act on any lag claim, from any channel. (No door, no record.)
  door                 Reject a report whose claimed identity can't produce that signal
                       on the channel it arrived on -- e.g. a public-channel sender
                       claiming an infrastructure lag metric. (EventLens: the sender
                       check / Reporter consistency.)
  door + ignore_clients
                       Also: the scaling decision reads ONLY the broker's own lag, from
                       the kafkametrics receiver on the inside channel. Never a client-
                       sent signal. This is standard practice (scale on the broker's lag)
                       and is the honest baseline the gate must beat.
  door + gate          Also: positive authorisation. Scale only if the broker's lag is
                       high AND sustained AND the system of record corroborates a real
                       backlog; an UNKNOWN record never authorises. (EventLens: the
                       evidence gate -- APPLIED/NOT_APPLIED/UNKNOWN + conditional act.)

The controller evaluates once per tick over a trailing window; each scale-up it would
execute is returned as a Decision. Thresholds are module constants, documented inline.
"""

from __future__ import annotations

from .model import (
    Observation, Recording, Decision, RecordAnswer, Channel, TARGET_GROUP,
)

# --- thresholds (my picks; documented so a reviewer can change them) ----------------
LAG_THRESHOLD = 5000        # messages behind before a scale-up is considered
CLIENT_LATENCY_MS = 2000    # a client-visible latency SLO, if the operator scales on one
TICK_S = 10.0               # evaluate every 10 s (the demo scrapes kafkametrics at 10 s)
WINDOW_S = 30.0             # look at the trailing 30 s
SUSTAIN_TICKS = 3           # the gate needs the lag high across this many inside scrapes
# A browser/client never legitimately reports a consumer-lag metric. These are the
# signal kinds that only an inside component can produce:
INFRA_ONLY_KINDS = {"lag"}
# Signal kinds a client can legitimately produce (used only when the operator has wired
# the autoscaler to a client-visible SLO as well as to broker lag -- scale_on_client_slo).
CLIENT_KINDS = {"client_latency"}


POLICIES = ["none", "door", "door_ignore_clients", "door_gate"]


def _lag_obs(window, group):
    return [o for o in window if o.kind == "lag" and o.group == group]


def _passes_door(o: Observation) -> bool:
    """The sender check: is this report's claimed identity consistent with its channel?

    A report that arrived on the public channel cannot carry a signal only an inside
    component produces (an infrastructure lag metric). Anything inside passes; a public
    report passes only if it claims a signal a client could legitimately produce.
    """
    if o.channel == Channel.INSIDE:
        return True
    return o.kind not in INFRA_ONLY_KINDS


def _record_answer(rec: Recording, t: float) -> RecordAnswer:
    """What the system of record says about a real backlog, as of time t.

    The record is the cumulative count of orders actually recorded in PostgreSQL. If the
    record is unreachable or stale we return UNKNOWN, which never authorises. If orders
    are still being recorded at roughly the pre-fault rate, there is no harmful backlog
    (NO_BACKLOG). If the recording rate has collapsed while work keeps arriving, the
    backlog is real (BACKLOG_REAL). This is the shop's analogue of "was this turn
    scored?": an authority the party asking for the repair cannot write.
    """
    samples = [r for r in rec.record if r.t <= t]
    if len(samples) < 2:
        return RecordAnswer.UNKNOWN
    recent = samples[-SUSTAIN_TICKS - 1:] if len(samples) > SUSTAIN_TICKS else samples
    if any(not r.available for r in recent):
        return RecordAnswer.UNKNOWN
    # recording rate over the recent window vs the earliest window we have
    def rate(a, b):
        if b.t == a.t:
            return 0.0
        return (b.orders_recorded - a.orders_recorded) / (b.t - a.t)
    baseline = rate(samples[0], samples[min(SUSTAIN_TICKS, len(samples) - 1)])
    current = rate(recent[0], recent[-1])
    if baseline <= 0:
        return RecordAnswer.UNKNOWN
    # A collapse to under a third of the baseline recording rate = a real backlog.
    return RecordAnswer.BACKLOG_REAL if current < 0.33 * baseline else RecordAnswer.NO_BACKLOG


def _high(obs_list) -> bool:
    return any(o.value >= LAG_THRESHOLD for o in obs_list)


def _high_lat(obs_list) -> bool:
    return any(o.value >= CLIENT_LATENCY_MS for o in obs_list)


def run(rec: Recording, policy: str, group: str = TARGET_GROUP,
        scale_on_client_slo: bool = False) -> list:
    """Replay the recording under one policy; return the Decisions it would execute.

    At most one scale-up per group is returned (a controller that has already scaled
    does not keep scaling); the first tick that authorises it is the Decision.

    scale_on_client_slo models an operator who has also wired the autoscaler to a
    client-visible latency SLO, not only broker lag. It is off by default (the default
    experiment scales on broker lag alone). With it on, the door and ignore_clients
    policies diverge: the door admits a genuine client's latency report (a client may
    speak on the public channel), while ignore_clients never scales on a client signal.
    """
    assert policy in POLICIES, policy
    if not rec.observations and not rec.record:
        return []
    end = max(
        [o.t for o in rec.observations] + [r.t for r in rec.record] + [rec.duration_s]
    )
    end = min(end, 24 * 3600)   # sanity cap: a scenario is minutes; guards against
                                # un-rebased epoch timestamps ever spinning the loop
    t = TICK_S
    # how many consecutive inside scrapes have shown high lag (for the gate)
    sustained = 0
    while t <= end + 1e-9:
        window = [o for o in rec.observations if t - WINDOW_S < o.t <= t]
        lag = _lag_obs(window, group)
        lat = [o for o in window if o.kind == "client_latency"]

        # Provenance is by channel, not by a self-claimed scope string: a lag report that
        # arrived on the inside channel can only have come from an inside component (the
        # broker scrape). A forger has only the public channel.
        inside_infra = [o for o in lag if o.channel == Channel.INSIDE]
        if _high(inside_infra):
            sustained += 1
        else:
            sustained = 0

        # Which observations each policy is willing to read as grounds to scale.
        if policy == "none":
            # trust anything, any channel: broker lag or (if wired) client latency
            trig = [o for o in lag if o.value >= LAG_THRESHOLD]
            if scale_on_client_slo:
                trig += [o for o in lat if o.value >= CLIENT_LATENCY_MS]
            if trig:
                return [Decision(t, group, trig)]

        elif policy == "door":
            # sender check only: drop a report whose claimed identity can't produce that
            # signal on its channel (a public sender claiming infra lag). A genuine
            # client's latency on the public channel passes.
            kept = [o for o in (lag + (lat if scale_on_client_slo else [])) if _passes_door(o)]
            trig = [o for o in kept
                    if (o.kind == "lag" and o.value >= LAG_THRESHOLD)
                    or (o.kind == "client_latency" and o.value >= CLIENT_LATENCY_MS)]
            if trig:
                return [Decision(t, group, trig)]

        elif policy == "door_ignore_clients":
            # read only the broker's own lag, inside channel, kafkametrics scope.
            # A client-visible SLO is never grounds to scale infrastructure here.
            trig = [o for o in inside_infra if o.value >= LAG_THRESHOLD]
            if trig:
                return [Decision(t, group, trig)]

        elif policy == "door_gate":
            # positive authorisation: sustained inside lag AND a record that corroborates
            # a real backlog; UNKNOWN never authorises. A client SLO breach authorises a
            # scale only if the record independently shows a real backlog.
            if sustained >= SUSTAIN_TICKS:
                answer = _record_answer(rec, t)
                if answer == RecordAnswer.BACKLOG_REAL:
                    trig = [o for o in inside_infra if o.value >= LAG_THRESHOLD]
                    return [Decision(t, group, trig, record_answer=answer.value)]

        t += TICK_S
    return []
