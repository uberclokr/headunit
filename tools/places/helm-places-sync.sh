#!/usr/bin/env bash
# Build the Overture offline-places index and push it live to the head unit.
#
#   tools/places/helm-places-sync.sh [REGION] [ADB_ADDR]
#
# REGION defaults to whatever the head unit's Settings pane has configured
# (read via /api/places using HELM_API_TOKEN from secret.properties at the
# repo root); pass it explicitly to override. Needs python3 with venv — on
# holmes run inside the distrobox:  distrobox enter ubuntu24 -- tools/...
# The DB transfer uses ~/Scripts/helm-chunk-push.sh when present (adb bulk
# over the WG tunnel stalls on large files), plain `adb push` otherwise.
# US+CA is ~1.9 GB — prefer running this while the truck is on the home LAN.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../.." && pwd)"
ADDR="${2:-10.255.1.6:5555}"
HU_IP="${ADDR%%:*}"
VENV="${HELM_PLACES_VENV:-$HOME/.cache/helm-places-venv}"
OUT="${TMPDIR:-/tmp}/helm-places.db"
STAGED="/data/local/tmp/helm-places.db"

REGION="${1:-}"
if [ -z "$REGION" ]; then
    TOKEN="$(sed -n 's/^HELM_API_TOKEN=//p' "$REPO/secret.properties" 2>/dev/null || true)"
    REGION="$(curl -sf -m 5 -H "X-Helm-Token: $TOKEN" "http://$HU_IP:8080/api/places" \
        | sed -n 's/.*"region":"\([A-Z_]*\)".*/\1/p' || true)"
    [ -n "$REGION" ] || { echo "could not read region from head unit — pass one: OREGON | OR_WA_ID | US_CA"; exit 1; }
    echo "head unit requests region: $REGION"
fi

[ -x "$VENV/bin/python" ] || python3 -m venv "$VENV"
"$VENV/bin/pip" show -q duckdb 2>/dev/null || "$VENV/bin/pip" install -q duckdb

"$VENV/bin/python" "$HERE/build_places_db.py" "$REGION" "$OUT"

adb connect "$ADDR" >/dev/null 2>&1 || true
if [ -x "$HOME/Scripts/helm-chunk-push.sh" ]; then
    SCRATCH="$(mktemp -d)"
    "$HOME/Scripts/helm-chunk-push.sh" "$OUT" "$STAGED" "$SCRATCH"
    rm -rf "$SCRATCH"
else
    adb -s "$ADDR" push "$OUT" "$STAGED"
fi

adb -s "$ADDR" shell am broadcast -a com.xterra.helm.PLACES_INGEST >/dev/null
echo "pushed + ingest requested — check: adb -s $ADDR logcat -d -s Helm | grep places"
rm -f "$OUT"
