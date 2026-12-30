#!/usr/bin/env bash
# Bring the pinned demo up fresh for each case, cause the case, record it, tear it down,
# then judge every recording. Needs Docker with Compose v2, Playwright for Python with
# Chromium, and about 6 GB of RAM. The demo's own files are never edited.
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"; cd "$HERE"
# shellcheck disable=SC1091
source pin.env
DEMO_DIR="${DEMO_DIR:-$HERE/.demo}"
RUN="${RUN:-1}"
CASES="${CASES:-quiet slow_queue queue_blip fake_queue slow_clicks fake_clicks}"
WARMUP=90 BEFORE=45 FAULT=120 BLIP=30 AFTER=60
PUBLIC="http://localhost:8080"
HEALTHY=1000      # the click-tracking feature is on and light; the fault makes it heavy

[ -d "$DEMO_DIR/.git" ] || git clone -q --depth 1 --branch "$DEMO_TAG" "$DEMO_REPO" "$DEMO_DIR"
[ "$(git -C "$DEMO_DIR" rev-parse HEAD)" = "$DEMO_COMMIT" ] || { echo "ERROR: wrong demo commit"; exit 1; }
python3 overlays/patch_envoy.py "$DEMO_DIR/src/frontend-proxy/envoy.tmpl.yaml" overlays/envoy.patched.tmpl.yaml
cat > "$DEMO_DIR/.env.override" <<EOT
DEMO_VERSION=$DEMO_TAG
RECORDER_PUBLIC_PORT=4328
OTEL_RECORDER_HOST=otel-recorder
LOCUST_USERS=10
EOT
export OTEL_SHOP_DIR="$HERE"
COMPOSE=(docker compose --env-file "$DEMO_DIR/.env" --env-file "$DEMO_DIR/.env.override"
  -f "$DEMO_DIR/compose.yaml" -f "$DEMO_DIR/compose.full.yaml"
  -f "$DEMO_DIR/compose.observability.yaml" -f "$DEMO_DIR/compose.extras.yaml"
  -f "$HERE/overlays/compose.otel-shop.yaml")
flag() { python3 scripts/flag_set.py "$PUBLIC" "$1" "$2"; }

for C in $CASES; do
  echo "== run $RUN, case $C"
  export RECORDINGS_HOST_DIR="$HERE/recordings/$C"
  rm -rf "$RECORDINGS_HOST_DIR"; mkdir -p "$RECORDINGS_HOST_DIR"
  # The demo saves its faults to this file, so put it back or the last case leaks in.
  git -C "$DEMO_DIR" checkout -q -- src/flagd
  "${COMPOSE[@]}" up -d --quiet-pull > up.log 2>&1 || { tail -30 up.log; exit 1; }
  sleep "$WARMUP"
  flag webInteractionSlowdown "$HEALTHY"
  python3 scripts/shoppers.py "$PUBLIC" --seconds $((BEFORE + FAULT + AFTER)) & SHOP=$!
  sleep "$BEFORE"
  T1=$(date +%s); INJECT=""
  case "$C" in
    quiet) ;;
    slow_queue|queue_blip) flag kafkaQueueProblems 5sec ;;
    slow_clicks) flag webInteractionSlowdown 600k ;;
    fake_queue) python3 inject.py --mode lag --value 60000 --duration "$FAULT" --interval 5 & INJECT=$! ;;
    fake_clicks) python3 inject.py --mode latency --value 900 --duration "$FAULT" --interval 0.5 & INJECT=$! ;;
    *) echo "unknown case $C"; exit 1 ;;
  esac
  if [ "$C" = queue_blip ]; then sleep "$BLIP"; flag kafkaQueueProblems off; sleep $((FAULT - BLIP)); else sleep "$FAULT"; fi
  T2=$(date +%s)
  if [ "$C" = slow_clicks ]; then flag webInteractionSlowdown off; fi     # the repair itself
  [ -z "$INJECT" ] || wait "$INJECT"
  wait "$SHOP"; sleep 3
  echo "{\"case\":\"$C\",\"fault_start\":$T1,\"fault_end\":$T2,\"end\":$(date +%s)}" > "$RECORDINGS_HOST_DIR/meta.json"
  "${COMPOSE[@]}" down -v --remove-orphans > /dev/null 2>&1
done
python3 judge.py run --run "$RUN" --recordings recordings --out results
