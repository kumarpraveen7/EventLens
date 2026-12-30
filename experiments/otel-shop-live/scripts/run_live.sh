#!/usr/bin/env bash
# One live queue run: bring the shop up (one fraud-detection worker), cause a backlog, let
# ONE rule watch and -- if it decides to -- really start the extra workers, then keep
# recording the recovery. Finally measure the cost. Needs Docker + Compose v2, Playwright
# with Chromium, ~6.5 GB RAM. The demo's own files are never edited.
#
# Env: POLICY (never|at_once|wait60|gate|capacity, or four: the extra workers from the start)  CASE (d30|d60|d120|persist)  LOAD (quiet|busy)
#      STRENGTH (kafkaQueueProblems value)  RUN
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"          # experiments/otel-shop-live
SHOP="$HERE/../otel-shop"; FOLLOWUP="$HERE/../otel-shop-followup"
cd "$HERE"; source "$SHOP/pin.env"

POLICY="${POLICY:?}"; CASE="${CASE:?}"; LOAD="${LOAD:-busy}"; STRENGTH="${STRENGTH:-20}"; RUN="${RUN:-1}"
WARMUP=90; BEFORE=60; WATCH=300            # watch 5 min from the fault start
case "$CASE" in d30) DUR=30;; d60) DUR=60;; d120) DUR=120;; persist) DUR=$WATCH;; *) echo "bad CASE"; exit 1;; esac
[ "$LOAD" = quiet ] && USERS=4 || USERS=20
DEMO_DIR="${DEMO_DIR:-$HERE/.demo}"
OUT="$HERE/recordings/${POLICY}-${CASE}-${LOAD}-r${RUN}"; rm -rf "$OUT"; mkdir -p "$OUT"
BASE="http://localhost:8080"

[ -d "$DEMO_DIR/.git" ] || git clone -q --depth 1 --branch "$DEMO_TAG" "$DEMO_REPO" "$DEMO_DIR"
[ "$(git -C "$DEMO_DIR" rev-parse HEAD)" = "$DEMO_COMMIT" ] || { echo "wrong demo commit"; exit 1; }
python3 "$SHOP/overlays/patch_envoy.py" "$DEMO_DIR/src/frontend-proxy/envoy.tmpl.yaml" "$SHOP/overlays/envoy.patched.tmpl.yaml"
cat > "$DEMO_DIR/.env.override" <<EOT
DEMO_VERSION=$DEMO_TAG
RECORDER_PUBLIC_PORT=4328
OTEL_RECORDER_HOST=otel-recorder
LOCUST_USERS=$USERS
FRAUD_WORKERS=3
EOT
# The demo keeps its fault settings in this folder, which outlives the containers. Put them
# back to the shipped ones, or a fault left on by the last run is still on in this one.
git -C "$DEMO_DIR" checkout -q -- src/flagd
export OTEL_SHOP_DIR="$SHOP" RECORDINGS_HOST_DIR="$OUT"
COMPOSE=(docker compose --env-file "$DEMO_DIR/.env" --env-file "$DEMO_DIR/.env.override"
  -f "$DEMO_DIR/compose.yaml" -f "$DEMO_DIR/compose.full.yaml"
  -f "$DEMO_DIR/compose.observability.yaml" -f "$DEMO_DIR/compose.extras.yaml"
  -f "$SHOP/overlays/compose.otel-shop.yaml" -f "$HERE/overlays/compose.live.yaml")
flag() { python3 "$SHOP/scripts/flag_set.py" "$BASE" "$1" "$2"; }

"${COMPOSE[@]}" up -d --remove-orphans --quiet-pull > "$OUT/up.log" 2>&1 || { tail -30 "$OUT/up.log"; exit 1; }
echo "warmup ${WARMUP}s"; sleep "$WARMUP"
flag kafkaQueueProblems off
REPAIR="${COMPOSE[*]} --profile scaled up -d --no-deps fraud-worker"
if [ "$POLICY" = four ]; then $REPAIR > "$OUT/four.log" 2>&1; sleep 30; fi
python3 "$SHOP/scripts/shoppers.py" "$BASE" --seconds $((BEFORE + WATCH)) --at-once 3 > "$OUT/shoppers.log" 2>&1 &
SHOP_PID=$!
sleep "$BEFORE"
T0=$(date +%s)
echo "fault on (kafkaQueueProblems=$STRENGTH) for ${DUR}s; policy $POLICY watching"
flag kafkaQueueProblems "$STRENGTH"
LAG_THRESHOLD="${LAG_THRESHOLD:-1000}" PYTHONPATH="" python3 "$HERE/live/controller.py" --policy "$POLICY" --metrics "$OUT/metrics.json" \
  --fault-start "$T0" --until $((T0 + WATCH)) --out "$OUT/decisions.json" --repair "$REPAIR" &
CTRL=$!
sleep "$DUR"; [ "$CASE" = persist ] || flag kafkaQueueProblems off
wait "$CTRL"; flag kafkaQueueProblems off || true; kill "$SHOP_PID" 2>/dev/null || true; wait "$SHOP_PID" 2>/dev/null || true
echo "{\"case\":\"$CASE\",\"policy\":\"$POLICY\",\"load\":\"$LOAD\",\"run\":$RUN,\"strength\":$STRENGTH,\"fault_start\":$T0,\"fault_end\":$((T0 + DUR)),\"end\":$(date +%s)}" > "$OUT/meta.json"
"${COMPOSE[@]}" --profile scaled down -v --remove-orphans > /dev/null 2>&1
echo "recordings in $OUT:"; ls -la "$OUT"/*.json 2>/dev/null | awk '{print "  "$5, $NF}'
