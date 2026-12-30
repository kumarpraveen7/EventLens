# Shared by run_live.sh and run_clicks_live.sh: get the pinned demo, clear any fault left on
# by the last run, and bring the shop up with the recorder.
# Needs HERE, OUT and USERS set. Give start_shop any extra compose files.
SHOP="$HERE/../otel-shop"; BASE="http://localhost:8080"
source "$SHOP/pin.env"
DEMO_DIR="${DEMO_DIR:-$HERE/.demo}"
rm -rf "$OUT"; mkdir -p "$OUT"

flag() { python3 "$SHOP/scripts/flag_set.py" "$BASE" "$1" "$2"; }

start_shop() {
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
    -f "$SHOP/overlays/compose.otel-shop.yaml")
  for f in "$@"; do COMPOSE+=(-f "$f"); done
  "${COMPOSE[@]}" up -d --remove-orphans --quiet-pull > "$OUT/up.log" 2>&1 || { tail -30 "$OUT/up.log"; exit 1; }
}
