"""The capacity rule: is the worker falling behind, and would more workers be enough?

The fixed gate asks whether work has stalled. A worker can keep working, even faster than
before, and still lose ground when messages arrive quicker than it handles them. This rule
compares the two rates, both from Kafka's own counts:

  handled  = growth of the committed offset
  arriving = growth of the committed offset plus the messages still waiting

When the queue has been long for three readings in a row, then over the last WINDOW_S:
  arriving <= handled                     leave it, the queue is not growing
  arriving <= handled * workers after     add workers, they can keep up
  arriving >  handled * workers after     ask a person, the repair would not be enough
  either count missing or out of date     ask a person

A long queue means the worker is never idle, so what it handles is what it can handle, and
four workers are taken to handle four times that. This is a separate rule, written after
the first live attempt; the fixed gate stays as it was.
"""

import fixed_gate
from otelshop import policies as P

WINDOW_S = 20.0        # from the first of the three long readings to the last
WORKERS_NOW, WORKERS_AFTER = 1, 4


def rates(rec, t, window=WINDOW_S):
    """(arriving, handled) per second over the last `window` seconds, or None if unknown."""
    done = {r.t: r.done for r in rec.record if r.t <= t}
    wait = {o.t: o.value for o in rec.observations if o.kind == "lag" and o.t <= t}
    both = sorted(set(done) & set(wait))
    if not both or t - both[-1] > fixed_gate.FRESH_S:
        return None
    b = both[-1]
    early = [x for x in both if b - x >= window - 1.0]      # readings jitter by ms
    if not early or b - early[-1] > window + fixed_gate.FRESH_S:
        return None
    a = early[-1]
    handled = (done[b] - done[a]) / (b - a)
    return handled + (wait[b] - wait[a]) / (b - a), handled


def judge(rec, t):
    """"add", "ask" or "leave" at time t."""
    if not fixed_gate.long_queue(rec, t):
        return "leave"
    r = rates(rec, t)
    if r is None:
        return "ask"
    arriving, handled = r
    if arriving <= handled:
        return "leave"
    return "add" if arriving <= handled * WORKERS_AFTER / WORKERS_NOW else "ask"


def run(rec):
    """(time it adds workers, time it asks a person). It decides once."""
    t = P.TICK_S
    while t <= rec.fault_end + 1e-9:
        v = judge(rec, t)
        if v != "leave":
            return (t, None) if v == "add" else (None, t)
        t += P.TICK_S
    return None, None
