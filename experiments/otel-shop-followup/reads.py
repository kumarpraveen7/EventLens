"""Pull every Kafka reading out of the ten runs' recordings, for recheck.py.
Usage: python3 reads.py FOLDER_WITH_RUN_ARTIFACTS > reads.csv"""

import glob
import os
import re
import sys

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "otel-shop"))
from otelshop.model import Channel, Recording, TARGET_GROUP

print("run,case,fault_start,fault_end,what,t,value")
for p in sorted(glob.glob(sys.argv[1] + "/run-*/recordings/*/recording.json")):
    run = re.search(r"run-(\d+)", p).group(1)
    r = Recording.load(p)
    head = f"{run},{r.case},{r.fault_start!r},{r.fault_end!r}"
    for o in r.observations:
        if o.kind == "lag" and o.group == TARGET_GROUP and o.channel == Channel.INSIDE:
            print(f"{head},waiting,{o.t!r},{o.value:.0f}")
    for s in r.record:
        print(f"{head},done,{s.t!r},{s.done}")
