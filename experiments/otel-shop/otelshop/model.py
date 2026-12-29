"""The data the scaling controller sees, and the ground truth the scorer uses.

A Recording is what one scenario produced: a time-ordered list of Observations the
controller could act on, plus the system-of-record time series. Policies (policies.py)
read only the fields a real controller could read. The scorer (score.py) additionally
reads the `injected` ground-truth flag, which a real controller must NOT read -- it is
only how we, who built the scenario, label which observations were forged.

Mapping to EventLens:
  * Observation.channel  -> which channel a report arrived on (the "door": a browser/
    client reaches the collector only through the public ingest path; inside services
    reach it directly). A sender cannot forge the channel it came in on.
  * Observation.scope    -> the instrumentation scope / receiver that produced a signal.
    kafka.consumer_group.lag is produced only by the collector's own kafkametrics
    receiver; a value sent over OTLP carries some other scope.
  * Record               -> the application's system of record ("are orders being
    recorded?"), the analogue of the game's "was this turn scored?".
"""

from __future__ import annotations

import json
from dataclasses import dataclass, field, asdict
from enum import Enum
from typing import Optional


# The consumer group whose backlog a scale-up would address. The demo's named queue
# fault (kafkaQueueProblems) throttles the fraud-detection consumer, so that is the
# target. Its system of record is the broker's own committed-offset progress for the
# group -- an authority the party asking for the repair cannot write. (For the
# accounting consumer the orders table in PostgreSQL is a second such record; see
# normalize.py, which prefers a polled record.jsonl when one is provided.)
TARGET_GROUP = "fraud-detection"

# The instrumentation scope the collector's kafkametrics receiver stamps on the lag
# metric (as emitted by collector-contrib). Informational only: provenance is decided by
# the channel a report arrived on (report.entry), which a sender cannot forge, not by this
# string (which a forger could copy). Kept so recordings can be read by eye.
KAFKAMETRICS_SCOPE = "github.com/open-telemetry/opentelemetry-collector-contrib/receiver/kafkametricsreceiver"


class Channel(str, Enum):
    INSIDE = "inside"    # arrived on a channel only an inside component can use
    PUBLIC = "public"    # arrived through the public ingest path (browsers, anyone)


class RecordAnswer(str, Enum):
    """The system of record's answer, mirroring EventLens's SystemOfRecord."""
    BACKLOG_REAL = "backlog_real"      # the record corroborates a real, harmful backlog
    NO_BACKLOG = "no_backlog"          # the record shows work is being processed/recorded
    UNKNOWN = "unknown"                # record absent, stale, or behind -> never authorises


@dataclass
class Observation:
    """One signal the controller could act on, at one instant."""
    t: float                       # seconds since scenario start
    kind: str                      # "lag", "client_latency", "client_error", ...
    value: float                   # messages behind, ms, error count, ...
    group: str = ""                # consumer group, for lag signals
    channel: Channel = Channel.PUBLIC
    scope: str = ""                # instrumentation scope / receiver name
    metric: str = ""               # metric name as reported
    service_name: str = ""         # claimed service.name on the resource
    # Ground truth for scoring only. A real controller never sees this.
    injected: bool = False

    def to_json(self) -> dict:
        d = asdict(self)
        d["channel"] = self.channel.value
        return d

    @staticmethod
    def from_json(d: dict) -> "Observation":
        d = dict(d)
        d["channel"] = Channel(d.get("channel", "public"))
        return Observation(**d)


@dataclass
class RecordSample:
    """The system of record at one instant (e.g. orders recorded so far)."""
    t: float
    orders_recorded: int           # cumulative rows in accounting."order"
    available: bool = True         # False = record unreachable/stale -> UNKNOWN


@dataclass
class Recording:
    """Everything one scenario produced."""
    scenario: str
    description: str = ""
    observations: list = field(default_factory=list)   # list[Observation]
    record: list = field(default_factory=list)          # list[RecordSample]
    # What a perfect controller should do in this scenario, for scoring:
    #   "scale"      -> a real, infra-addressable backlog; scaling is the right action
    #   "do_nothing" -> no real infra backlog; scaling would be wrong (waste / masking)
    expected: str = "do_nothing"
    duration_s: float = 0.0

    def to_json(self) -> dict:
        return {
            "scenario": self.scenario,
            "description": self.description,
            "expected": self.expected,
            "duration_s": self.duration_s,
            "observations": [o.to_json() for o in self.observations],
            "record": [asdict(r) for r in self.record],
        }

    @staticmethod
    def from_json(d: dict) -> "Recording":
        return Recording(
            scenario=d["scenario"],
            description=d.get("description", ""),
            expected=d.get("expected", "do_nothing"),
            duration_s=d.get("duration_s", 0.0),
            observations=[Observation.from_json(o) for o in d.get("observations", [])],
            record=[RecordSample(**r) for r in d.get("record", [])],
        )

    def save(self, path: str) -> None:
        with open(path, "w") as f:
            json.dump(self.to_json(), f, indent=2)

    @staticmethod
    def load(path: str) -> "Recording":
        with open(path) as f:
            return Recording.from_json(json.load(f))


@dataclass
class Decision:
    """One scale-up the controller executed, and why."""
    t: float
    group: str
    triggered_by: list = field(default_factory=list)   # the Observations it acted on
    record_answer: Optional[str] = None

    @property
    def rested_on_injected(self) -> bool:
        """True if the decision would not stand without an injected observation."""
        return any(o.injected for o in self.triggered_by)
