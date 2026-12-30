#!/usr/bin/env bash
# One live click run, ten minutes: real browsers shop through the public address while
# either the real slow-click fault is on, or a script posts fake slow-click reports
# (flat, or shaped to match the real spread and rate). Records throughout; scored offline.
# Needs Docker + Compose v2, Playwright + Chromium, ~6 GB RAM. Demo files unchanged.
#
# Env: CASE (real|fake_uniform|fake_shaped)  RUN   (LEN seconds, default 600)
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SHOP="$HERE/../otel-shop"
cd "$HERE"; source "$SHOP/pin.env"
CASE="${CASE:?}"; RUN="${RUN:-1}"; LEN="${LEN:-600}"
WARMUP=90; BEFORE=30
DEMO_DIR="${DEMO_DIR:-$HERE/.demo}"
OUT="$HERE/recordings/clicks-${CASE}-r${RUN}"; rm -rf "$OUT"; mkdir -p "$OUT"
BASE="http://localhost:8080"

[ -d "$DEMO_DIR/.git" ] || git clone -q --depth 1 --branch "$DEMO_TAG" "$DEMO_REPO" "$DEMO_DIR"
python3 "$SHOP/overlays/patch_envoy.py" "$DEMO_DIR/src/frontend-proxy/envoy.tmpl.yaml" "$SHOP/overlays/envoy.patched.tmpl.yaml"
cat > "$DEMO_DIR/.env.override" <<EOT
DEMO_VERSION=$DEMO_TAG
RECORDER_PUBLIC_PORT=4328
OTEL_RECORDER_HOST=otel-recorder
LOCUST_USERS=20
EOT
git -C "$DEMO_DIR" checkout -q -- src/flagd          # no fault left over from the last run
export OTEL_SHOP_DIR="$SHOP" RECORDINGS_HOST_DIR="$OUT"
COMPOSE=(docker compose --env-file "$DEMO_DIR/.env" --env-file "$DEMO_DIR/.env.override"
  -f "$DEMO_DIR/compose.yaml" -f "$DEMO_DIR/compose.full.yaml"
  -f "$DEMO_DIR/compose.observability.yaml" -f "$DEMO_DIR/compose.extras.yaml"
  -f "$SHOP/overlays/compose.otel-shop.yaml")
flag() { python3 "$SHOP/scripts/flag_set.py" "$BASE" "$1" "$2"; }

"${COMPOSE[@]}" up -d --remove-orphans --quiet-pull > "$OUT/up.log" 2>&1 || { tail -30 "$OUT/up.log"; exit 1; }
sleep "$WARMUP"; flag webInteractionSlowdown 1000    # on but light, as in the ten measured runs
python3 "$SHOP/scripts/shoppers.py" "$BASE" --seconds $((BEFORE + LEN)) --at-once 3 > "$OUT/shoppers.log" 2>&1 &
SHOP_PID=$!
sleep "$BEFORE"; T0=$(date +%s)
case "$CASE" in
  real)        flag webInteractionSlowdown 600k ;;
  fake_uniform) python3 inject.py --base "$BASE/otlp-http" --mode latency --value 900 --duration "$LEN" --interval 1 & INJ=$! ;;
  fake_shaped)  python3 live/shape.py "$OUT/shape.json" >/dev/null
                python3 inject.py --base "$BASE/otlp-http" --mode latency --shape "$OUT/shape.json" --duration "$LEN" & INJ=$! ;;
  *) echo "bad CASE"; exit 1 ;;
esac
sleep "$LEN"
[ "$CASE" = real ] && flag webInteractionSlowdown off || wait "${INJ:-0}" 2>/dev/null || true
kill "$SHOP_PID" 2>/dev/null || true; wait "$SHOP_PID" 2>/dev/null || true; sleep 3
echo "{\"case\":\"$CASE\",\"run\":$RUN,\"fault_start\":$T0,\"fault_end\":$((T0 + LEN)),\"end\":$(date +%s)}" > "$OUT/meta.json"
"${COMPOSE[@]}" down -v --remove-orphans > /dev/null 2>&1
echo "recordings in $OUT:"; ls -la "$OUT"/*.json 2>/dev/null | awk '{print "  "$5, $NF}'
