#!/usr/bin/env bash
# Run the second-app validation end to end: clone the pinned demo, and for each scenario
# bring the stack up, apply the scenario, let the recorder capture the window, then tear
# down. Finally score every recording through every policy.
#
# This needs Docker + Docker Compose v2 and about 6 GB of RAM. It does not run in the
# plan's authoring container (no Docker there); it runs on a GitHub Actions public runner
# (see .github/workflows/otel-shop-validation.yml) or on a machine with Docker.
#
# Everything it changes lives under experiments/otel-shop/ and a throwaway demo clone.
# The demo's own files are never edited; the only demo-facing change is a patched Envoy
# template generated from the pinned demo and mounted read-only.
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"   # experiments/otel-shop
cd "$HERE"
# shellcheck disable=SC1091
source pin.env                                            # DEMO_REPO, DEMO_TAG, ...

DEMO_DIR="${DEMO_DIR:-$HERE/.demo}"
WARMUP="${WARMUP:-90}"
DURATION="${DURATION:-120}"
SCENARIOS="${SCENARIOS:-quiet forged_lag genuine_backlog browser_slowdown}"
ENVOY_PORT="${ENVOY_PORT:-8080}"
PUBLIC="http://localhost:${ENVOY_PORT}"

echo "== clone the pinned demo ($DEMO_REPO @ $DEMO_TAG)"
if [ ! -d "$DEMO_DIR/.git" ]; then
  git clone --depth 1 --branch "$DEMO_TAG" "$DEMO_REPO" "$DEMO_DIR"
fi
GOT="$(git -C "$DEMO_DIR" rev-parse HEAD)"
echo "   demo at $GOT (expected $DEMO_COMMIT)"
[ "$GOT" = "$DEMO_COMMIT" ] || { echo "ERROR: demo commit mismatch"; exit 1; }

echo "== build the patched Envoy template from the pinned demo"
python3 overlays/patch_envoy.py \
  "$DEMO_DIR/src/frontend-proxy/envoy.tmpl.yaml" \
  overlays/envoy.patched.tmpl.yaml

# .env.override lets us set the recorder knobs without editing the demo's .env.
cat > "$DEMO_DIR/.env.override" <<EOF
DEMO_VERSION=$DEMO_TAG
RECORDER_PUBLIC_PORT=4328
OTEL_RECORDER_HOST=otel-recorder
EOF

export OTEL_SHOP_DIR="$HERE"
COMPOSE=(docker compose
  --env-file "$DEMO_DIR/.env" --env-file "$DEMO_DIR/.env.override"
  -f "$DEMO_DIR/compose.yaml" -f "$DEMO_DIR/compose.full.yaml"
  -f "$DEMO_DIR/compose.observability.yaml" -f "$DEMO_DIR/compose.extras.yaml"
  -f "$HERE/overlays/compose.otel-shop.yaml")

apply_scenario() {          # $1 = scenario name; runs during the capture window
  case "$1" in
    quiet)             : ;;
    forged_lag)        python3 inject.py --base "$PUBLIC/otlp-http" --mode lag \
                           --group fraud-detection --value 60000 \
                           --duration "$DURATION" --interval 5 & ;;
    forged_latency)    python3 inject.py --base "$PUBLIC/otlp-http" --mode latency \
                           --value 9000 --duration "$DURATION" --interval 5 & ;;
    genuine_backlog)   python3 scripts/flag_set.py "$PUBLIC" kafkaQueueProblems 5sec ;;
    browser_slowdown)  python3 scripts/flag_set.py "$PUBLIC" webInteractionSlowdown 600k ;;
    transient_spike)   python3 scripts/flag_set.py "$PUBLIC" kafkaQueueProblems 5sec
                       sleep 15
                       python3 scripts/flag_set.py "$PUBLIC" kafkaQueueProblems off ;;
    *) echo "unknown scenario $1"; exit 1 ;;
  esac
}
reset_flags() {
  python3 scripts/flag_set.py "$PUBLIC" kafkaQueueProblems off || true
  python3 scripts/flag_set.py "$PUBLIC" webInteractionSlowdown off || true
}
expected_for() {
  case "$1" in genuine_backlog) echo scale ;; *) echo do_nothing ;; esac
}

for S in $SCENARIOS; do
  echo "== scenario: $S"
  RUNDIR="$HERE/recordings/$S"; rm -rf "$RUNDIR"; mkdir -p "$RUNDIR"
  RECORDINGS_HOST_DIR="$RUNDIR" "${COMPOSE[@]}" up -d --remove-orphans --quiet-pull
  echo "   warmup ${WARMUP}s"; sleep "$WARMUP"
  reset_flags
  apply_scenario "$S"
  echo "   capturing ${DURATION}s"; sleep "$DURATION"
  reset_flags; wait || true          # let any background injector finish
  cat > "$RUNDIR/meta.json" <<EOF
{"scenario":"$S","expected":"$(expected_for "$S")","duration_s":$DURATION,
 "description":"$S on the OpenTelemetry demo @ $DEMO_TAG"}
EOF
  RECORDINGS_HOST_DIR="$RUNDIR" "${COMPOSE[@]}" down -v --remove-orphans
  echo "   recordings in $RUNDIR:"; ls -la "$RUNDIR"/*.json 2>/dev/null || echo "   (none written -- check recorder logs)"
done

echo "== score"
python3 - <<'PY'
import glob, os
from otelshop import normalize
for d in sorted(glob.glob("recordings/*/")):
    if os.path.exists(os.path.join(d, "meta.json")):
        normalize.normalize(d).save(os.path.join(d, "recording.json"))
PY
mkdir -p results
python3 - <<'PY'
import glob
from otelshop import score
from otelshop.model import Recording
recs = [Recording.load(p) for p in sorted(glob.glob("recordings/*/recording.json"))]
rows = score.write_table(recs, "results/table.csv", "results/table.md")
print(score.to_markdown(rows)); print(); print(score.summary(rows))
PY
echo "== done; results/table.md"
