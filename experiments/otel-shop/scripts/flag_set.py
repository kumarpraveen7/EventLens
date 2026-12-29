#!/usr/bin/env python3
"""Turn a demo feature flag on or off through flagd's write API (via the public proxy).

The demo exposes flagd's read/write JSON at /feature/api/{read,write} through Envoy, the
same endpoint its own Cypress tests use. We read the current flag set, change one flag's
defaultVariant, and write it back.

Usage: flag_set.py <base_url> <flag> <variant>     e.g.
       flag_set.py http://localhost:8080 kafkaQueueProblems 5sec
       flag_set.py http://localhost:8080 webInteractionSlowdown off
"""

import json
import sys
import urllib.request


def _req(url, data=None):
    r = urllib.request.Request(url, data=(json.dumps(data).encode() if data else None),
                               headers={"Content-Type": "application/json"},
                               method="POST" if data else "GET")
    with urllib.request.urlopen(r, timeout=15) as resp:
        text = resp.read().decode()
        return json.loads(text) if text.strip().startswith("{") else {}


def main():
    base, flag, variant = sys.argv[1], sys.argv[2], sys.argv[3]
    body = _req(f"{base}/feature/api/read")
    flags = body.get("flags", body)
    if flag not in flags:
        sys.exit(f"flag {flag!r} not found; have: {sorted(flags)[:12]}...")
    if variant.isdigit():                       # a value the demo has no name for
        flags[flag]["variants"][variant] = int(variant)
    if variant not in flags[flag].get("variants", {}):
        sys.exit(f"variant {variant!r} not in {flag}; have: {list(flags[flag]['variants'])}")
    flags[flag]["defaultVariant"] = variant
    _req(f"{base}/feature/api/write", {"data": body})
    print(f"set {flag} -> {variant}")


if __name__ == "__main__":
    main()
