"""Pull the Kafka readings and the click reports out of the ten runs' recordings.
Usage: python3 extract.py reads|clicks FOLDER_WITH_RUN_ARTIFACTS > reads.csv|clicks.csv"""

import glob
import os
import re
import sys

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "otel-shop"))
from otelshop.model import Channel, Recording, TARGET_GROUP

what, folder = sys.argv[1:]
print("run,case,fault_start,fault_end,what,t,value" if what == "reads" else
      "run,case,fault_start,fault_end,t,session,ms,fake")
for p in sorted(glob.glob(folder + "/run-*/recordings/*/recording.json")):
    run = re.search(r"run-(\d+)", p).group(1)
    r = Recording.load(p)
    head = f"{run},{r.case},{r.fault_start!r},{r.fault_end!r}"
    if what == "clicks":
        number = {}                                   # sessions become 0, 1, 2 ...
        for o in r.observations:
            if o.kind == "slow_click":
                n = number.setdefault(o.session, len(number))
                print(f"{head},{o.t:.3f},{n},{o.value:g},{int(o.injected)}")
        continue
    for o in r.observations:
        if o.kind == "lag" and o.group == TARGET_GROUP and o.channel == Channel.INSIDE:
            print(f"{head},waiting,{o.t!r},{o.value:.0f}")
    for s in r.record:
        print(f"{head},done,{s.t!r},{s.done}")
