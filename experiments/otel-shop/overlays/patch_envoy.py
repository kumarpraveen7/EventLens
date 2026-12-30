#!/usr/bin/env python3
"""Derive a patched Envoy template from the pinned demo's own template.

The only change to the demo: route the public telemetry ingress (/otlp-http/) to the
recorder collector instead of straight to the demo's collector, so a report's channel
(public vs inside) is established by where it arrives, which a sender cannot forge.

Inside services are untouched: they talk to the demo's collector directly, not through
Envoy, so they stay on the inside channel.

We generate the patched file from the demo's own envoy.tmpl.yaml at the pinned tag
rather than vendoring a copy, so it tracks the pinned demo and the diff stays one route
plus one cluster. Two new envsubst variables are introduced, supplied by compose:
OTEL_RECORDER_HOST and RECORDER_PUBLIC_PORT.
"""

import re
import sys

NEW_CLUSTER = """    - name: otel_recorder_public
      type: STRICT_DNS
      lb_policy: ROUND_ROBIN
      typed_dns_resolver_config: *dns_resolver
      load_assignment:
        cluster_name: otel_recorder_public
        endpoints:
          - lb_endpoints:
              - endpoint:
                  address:
                    socket_address:
                      address: ${OTEL_RECORDER_HOST}
                      port_value: ${RECORDER_PUBLIC_PORT}
"""


def patch(text: str) -> str:
    # 1) Repoint ONLY the /otlp-http/ route's cluster (not the access-log cluster).
    route_re = re.compile(
        r'(- match: \{ prefix: "/otlp-http/" \}\s*\n\s*route:\s*\n\s*\{\s*\n\s*cluster: )'
        r'opentelemetry_collector_http(,)',
        re.MULTILINE)
    text, n = route_re.subn(r'\1otel_recorder_public\2', text)
    if n != 1:
        raise SystemExit(f"expected exactly one /otlp-http/ route to repoint, found {n}")

    # 2) Add the recorder cluster right after the collector-http cluster definition.
    anchor = "                      port_value: ${OTEL_COLLECTOR_PORT_HTTP}\n"
    if text.count(anchor) != 1:
        raise SystemExit("could not find the collector-http cluster endpoint to anchor after")
    text = text.replace(anchor, anchor + NEW_CLUSTER, 1)
    return text


def main():
    if len(sys.argv) != 3:
        raise SystemExit("usage: patch_envoy.py <demo envoy.tmpl.yaml> <out patched.yaml>")
    with open(sys.argv[1]) as f:
        src = f.read()
    with open(sys.argv[2], "w") as f:
        f.write(patch(src))
    print(f"patched Envoy template -> {sys.argv[2]} (/otlp-http/ now routes to the recorder)")


if __name__ == "__main__":
    main()
