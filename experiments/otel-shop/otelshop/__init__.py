"""EventLens second-app validation on the OpenTelemetry demo (Astronomy Shop).

This package is the self-contained add-on described in experiments/otel-shop/README.md.
It does not touch EventLens's own game code. It takes the OpenTelemetry demo as a
pinned, unmodified dependency (see pin.env) and adds, on top of it:

  * a scaling controller with four defence policies (policies.py),
  * a normaliser from the collector's file output to a Recording (normalize.py),
  * a scorer that replays one recording through every policy (score.py),
  * an injector of unauthenticated client-shaped telemetry (../inject.py).

The point is to test one EventLens claim on an independent event-driven system:
that an automatic repair which reaches shared infrastructure (here, scaling a Kafka
consumer) must rest on evidence from beyond the party that asks for it, and that the
application's own record settles it, with UNKNOWN never authorising.
"""
