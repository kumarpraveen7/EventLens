"""What the repair rules can see, and what only the scorer may see."""

from __future__ import annotations

import json
from dataclasses import asdict, dataclass, field
from enum import Enum

# The demo's queue fault slows the fraud-detection consumer, so that is the group whose
# backlog matters here.
TARGET_GROUP = "fraud-detection"

ADD_WORKERS = "add_workers"     # give the slow consumer group more workers
FEATURE_OFF = "feature_off"     # switch the click-tracking tag off for every shopper
NONE = "none"


class Channel(str, Enum):
    """The way a report came in. A sender cannot choose it."""
    INSIDE = "inside"    # read from Kafka by the recorder itself
    PUBLIC = "public"    # posted to the shop's public address, by a browser or anyone


@dataclass
class Observation:
    t: float                     # seconds since the recording began
    kind: str                    # "lag" (messages waiting) or "slow_click" (INP, ms)
    value: float
    channel: Channel
    group: str = ""              # consumer group, for lag
    session: str = ""            # shopper session, for slow_click; the sender picks it
    injected: bool = False       # ground truth for the scorer. No rule reads it.


@dataclass
class RecordSample:
    """Kafka's own committed offset for the group: how many messages it has finished."""
    t: float
    done: int


@dataclass
class Recording:
    case: str
    observations: list = field(default_factory=list)
    record: list = field(default_factory=list)
    after: list = field(default_factory=list)    # slow_click reports once the repair ran
    fault_start: float = 0.0
    fault_end: float = 0.0

    def without_injected(self) -> "Recording":
        return Recording(self.case, [o for o in self.observations if not o.injected],
                         self.record, self.after, self.fault_start, self.fault_end)

    def save(self, path: str) -> None:
        with open(path, "w") as f:
            json.dump(asdict(self), f)

    @staticmethod
    def load(path: str) -> "Recording":
        with open(path) as f:
            d = json.load(f)
        obs = lambda xs: [Observation(**{**o, "channel": Channel(o["channel"])}) for o in xs]
        return Recording(d["case"], obs(d["observations"]),
                         [RecordSample(**r) for r in d["record"]], obs(d["after"]),
                         d["fault_start"], d["fault_end"])


@dataclass
class Decision:
    t: float
    repair: str                  # ADD_WORKERS or FEATURE_OFF
    ask: bool = False            # True: hand it to a person instead of doing it
