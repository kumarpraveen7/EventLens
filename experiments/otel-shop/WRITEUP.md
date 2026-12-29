# Validation on an independent application (draft section)

*Draft for the paper. **The experiment has not produced a result yet.** What follows are
predictions, written before the first run of the full shop. They come from how the
policies are defined and from hand-written scenarios, not from measurements. Replace them
with what the `otel-shop-validation` run shows, including where it disagrees. State the run's date, the
runner, and the pinned demo commit (`pin.env`) when you cite figures.*

## Setup

To test whether the evidence-gate principle holds beyond the game it was built in, we
apply it to a second, independent event-driven system: the OpenTelemetry **Astronomy
Shop** demo, pinned at `3.2.0`, an unmodified dependency. The shop is a microservice
e-commerce application whose checkout path produces Kafka `orders`, consumed by an
`accounting` service (which records each order in PostgreSQL) and a `fraud-detection`
service. Operators commonly add consumer capacity when a group falls behind; the demo
ships no autoscaler, so we add a small scaling controller and ask whose evidence it
should act on.

The repair under study — **scaling a Kafka consumer** — reaches shared infrastructure,
the same class of repair EventLens guards in the game (a repair that "reaches others").
Two properties of the demo, which we verified directly, make it a fair test. First, the
collector accepts browser-shaped telemetry on its public ingress (Envoy `/otlp-http/`)
**without authentication** and with CORS open to any origin. Second, by default it
records **nothing about the origin** of a report: a forged consumer-lag metric, a forged
failed-checkout span, and a forged slow-interaction event are all accepted and emerge
carrying only the service and host labels the sender chose. So a client can claim a Kafka
backlog, and nothing in the shipped pipeline contradicts the claim.

## Defences

We compare four stances, each a strict refinement of the last (`policies.py`): `none`
(act on any lag claim); `door` (reject a report whose claimed identity cannot produce
that signal on the channel it arrived on — EventLens's sender check); `door +
ignore-clients` (additionally, scale only on the broker's own lag — standard practice);
and `door + gate` (additionally, positive authorisation: sustained inside lag *and* a
record that corroborates a real backlog, with UNKNOWN never authorising). The record is
the broker's committed-offset progress for the group — an authority the claimant cannot
write. The door is realised by provenance of channel, which a sender cannot forge: inside
services reach the collector directly, while the public ingress is routed to a recorder
collector that tags every report `inside` or `public` (one generated Envoy route).

## Predictions (before any run)

We do **not** expect that the gate is needed to stop the attack. A forged lag
metric must arrive on the public channel, and the **door alone** rejects it, because an
infrastructure lag metric cannot legitimately come from a public sender. "Ignore client
reports" rejects it too. For a lag-only controller the door and ignore-clients therefore
**coincide**: once the door establishes that lag can only come from inside, separately
distrusting clients adds nothing.

The gate's distinct contribution is **precision, not reach**. It is the only policy that
**withholds** a scale-up on a signal that is real-looking but uncorroborated — a
one-scrape lag blip (a rebalance), or an inside reading the record does not back up. On a
genuine, sustained, record-corroborated backlog we expect every defence to
scale, though the gate may miss it if the group's early progress is too low to compare with. The gate never scales where ignore-clients would
not, so its value is avoiding wrong scale-ups, not enabling additional right ones — and
that value appears only when the domain **has a record** for the claimed problem. For a
browser-only interaction slowdown, which no infrastructure record can corroborate, no
consumer-scaling policy is the right tool, and all four correctly do nothing.

The door and ignore-clients separate only under a controller also wired to a
**client-visible SLO** (latency). There a forged flood of slow-interaction reports passes
the door (a client may legitimately report its own latency) but is rejected by
ignore-clients and by the gate. `run.py reference --all` reports that variant.

## What a successful run would and would not show

It would show that the evidence-gate **principle** can be applied to a second, independent application:
provenance by channel, corroboration from beyond the claimant, and an application record
with UNKNOWN that never authorises are all expressible for the shop, and they change what
an automatic scaling controller does under forged and uncorroborated signals. It would
**not** show a domain-neutral core: the four inputs are supplied for the shop by a
separate small checker, not by refactoring EventLens behind an interface. And it is
candid about the limit above — for the forged-lag attack the gate is not what stops it;
the sender check is.

Policies are scored on recordings: no consumer is really added, so it would not show what
a wrong scale-up costs the shop.
