#!/usr/bin/env bash
# One command for the live Boosties segment.
#
#   scripts/boosties-now.sh                 # cutoff = right now, recorded
#   scripts/boosties-now.sh --since auto    # next year: resume from the cutoff
#
# Writes /tmp/boosties-live.md, /tmp/boosties-live.json and
# /tmp/boosties-live-campaign.json, and records the cutoff in
# docs/boosties-cutoff.json so the next Boosties starts where this one ended.
#
# Override with BOOSTIES_SHOW, BOOSTIES_CAMPAIGN, BOOSTIES_OUT, or pass any
# boosties-sheet.py flag through (e.g. --ledger for a dry run).
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
out="${BOOSTIES_OUT:-/tmp/boosties-live}"
exec python3 "$here/boosties-sheet.py" \
  --show "${BOOSTIES_SHOW:-lup}" \
  --campaign "${BOOSTIES_CAMPAIGN:-lup-700-brent}" \
  --until "$(date +%s)" \
  --record \
  --out "$out" \
  "$@"
