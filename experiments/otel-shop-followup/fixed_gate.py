"""The queue half of the gate with its two faults fixed. The original, in
../otel-shop/otelshop/policies.py, stays as it was when the ten runs were measured.

1. One long reading could count as three looks in a row. Now three separate readings in a
   row must be long.
2. Old progress figures were used as if they were current, and "can't tell" was treated
   like "no problem". Now, if the queue is long but Kafka's progress is missing, out of
   date, or has no normal pace to compare with, a person is asked.
"""

from otelshop import policies as P

FRESH_S = 15.0       # readings come every 10 s, so an older newest one means they stopped


def progress(rec, t):
    """"stalled", "moving" or "unknown", from Kafka's own offsets up to time t."""
    s, n = [r for r in rec.record if r.t <= t], P.SUSTAIN_TICKS
    if len(s) <= n or t - s[-1].t > FRESH_S:
        return "unknown"
    rate = lambda a, b: (b.done - a.done) / (b.t - a.t) if b.t > a.t else 0.0
    early, now = rate(s[0], s[n]), rate(s[-n - 1], s[-1])
    if early <= 0:
        return "unknown"
    return "stalled" if now < P.STALLED * early else "moving"


def long_queue(rec, t):
    """Were the last three separate readings all long, with none missing?"""
    last = [o for o in rec.observations if o.kind == "lag" and o.t <= t][-P.SUSTAIN_TICKS:]
    times = [o.t for o in last] + [t]
    return (len(last) == P.SUSTAIN_TICKS and all(o.value >= P.LAG_THRESHOLD for o in last)
            and all(b - a <= FRESH_S for a, b in zip(times, times[1:])))


def run(rec):
    """(time it adds workers, time it asks a person); None where it never does."""
    act = ask = None
    t = P.TICK_S
    while t <= rec.fault_end + 1e-9 and act is None:
        if long_queue(rec, t):
            p = progress(rec, t)
            if p == "stalled":
                act = t
            elif p == "unknown" and ask is None:
                ask = t
        t += P.TICK_S
    return act, ask
