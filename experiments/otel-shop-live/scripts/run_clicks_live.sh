#!/usr/bin/env bash
# One live click run, ten minutes: real browsers shop through the public address while
# either the real slow-click fault is on, or a script posts fake slow-click reports
# (flat, or shaped to match the real spread and rate). Records throughout; scored offline.
# Needs Docker + Compose v2, Playwright + Chromium, ~6 GB RAM. Demo files unchanged.
#
# Env: CASE (real|fake_uniform|fake_shaped)  RUN   (LEN seconds, default 600)
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$HERE"
CASE="${CASE:?}"; RUN="${RUN:-1}"; LEN="${LEN:-600}"
WARMUP=90; BEFORE=30
USERS=20
OUT="$HERE/recordings/clicks-${CASE}-r${RUN}"
source "$HERE/scripts/common.sh"
start_shop
sleep "$WARMUP"; flag webInteractionSlowdown 1000    # on but light, as in the ten measured runs
python3 "$SHOP/scripts/shoppers.py" "$BASE" --seconds $((BEFORE + LEN)) --at-once 3 > "$OUT/shoppers.log" 2>&1 &
SHOP_PID=$!
sleep "$BEFORE"; T0=$(date +%s)
case "$CASE" in
  real)        flag webInteractionSlowdown 600k ;;
  fake_uniform) python3 "$SHOP/inject.py" --base "$BASE/otlp-http" --mode latency --value 900 --duration "$LEN" --interval 1 & INJ=$! ;;
  fake_shaped)  python3 live/shape.py "$OUT/shape.json" >/dev/null
                python3 "$SHOP/inject.py" --base "$BASE/otlp-http" --mode latency --shape "$OUT/shape.json" --duration "$LEN" & INJ=$! ;;
  *) echo "bad CASE"; exit 1 ;;
esac
sleep "$LEN"
[ "$CASE" = real ] && flag webInteractionSlowdown off || wait "${INJ:-0}" 2>/dev/null || true
kill "$SHOP_PID" 2>/dev/null || true; wait "$SHOP_PID" 2>/dev/null || true; sleep 3
echo "{\"case\":\"$CASE\",\"run\":$RUN,\"fault_start\":$T0,\"fault_end\":$((T0 + LEN)),\"end\":$(date +%s)}" > "$OUT/meta.json"
"${COMPOSE[@]}" down -v --remove-orphans > /dev/null 2>&1
echo "recordings in $OUT:"; ls -la "$OUT"/*.json 2>/dev/null | awk '{print "  "$5, $NF}'
