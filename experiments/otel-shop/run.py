#!/usr/bin/env python3
"""Orchestrator for the second-app validation.

Usage:
  python run.py reference [--all]
      Score the synthetic reference scenarios (otelshop/reference_scenarios.py) and
      write results/reference_table.{md,csv}. This needs no Docker and shows what the
      table looks like; it is NOT the experiment's result.

  python run.py score --recordings DIR [--out results]
      Load real recordings (one <scenario>.json per scenario, written by normalize.py
      from the collector's file output) and write results/table.{md,csv}. This is the
      real result; the GitHub Actions workflow runs it after the demo has produced the
      recordings under load.
"""

import argparse
import glob
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from otelshop import score, reference_scenarios
from otelshop.model import Recording


def main():
    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)

    r = sub.add_parser("reference", help="score the synthetic reference scenarios")
    r.add_argument("--all", action="store_true",
                   help="include the SLO-only forged_client_latency scenario")
    r.add_argument("--out", default="results")

    s = sub.add_parser("score", help="score real recordings from a directory")
    s.add_argument("--recordings", required=True)
    s.add_argument("--out", default="results")

    a = ap.parse_args()
    os.makedirs(a.out, exist_ok=True)

    if a.cmd == "reference":
        # Default controller: scales on broker lag alone (the approved scope).
        recs = reference_scenarios.build("default")
        base = os.path.join(a.out, "reference_table")
        rows = score.write_table(recs, base + ".csv", base + ".md")
        print("SYNTHETIC REFERENCE -- lag-only controller (not the experiment result)")
        print(score.to_markdown(rows))
        print("\n" + score.summary(rows))
        print(f"\nwrote {base}.md and {base}.csv")
        if a.all:
            # Extended: an operator who also scales on a client-visible latency SLO.
            recs2 = reference_scenarios.build("all")
            base2 = os.path.join(a.out, "reference_table_slo")
            rows2 = score.write_table(recs2, base2 + ".csv", base2 + ".md",
                                      scale_on_client_slo=True)
            print("\n\nSYNTHETIC REFERENCE -- controller also wired to a client latency SLO")
            print(score.to_markdown(rows2))
            print("\n" + score.summary(rows2))
            print(f"\nwrote {base2}.md and {base2}.csv")
        return
    else:
        paths = sorted(glob.glob(os.path.join(a.recordings, "*.json")))
        if not paths:
            sys.exit(f"no recordings (*.json) in {a.recordings}")
        recs = [Recording.load(p) for p in paths]
        base = os.path.join(a.out, "table")
        rows = score.write_table(recs, base + ".csv", base + ".md")
        banner = f"RESULT from {len(recs)} recordings in {a.recordings}"

    print(banner)
    print(score.to_markdown(rows))
    print()
    print(score.summary(rows))
    print(f"\nwrote {base}.md and {base}.csv")


if __name__ == "__main__":
    main()
