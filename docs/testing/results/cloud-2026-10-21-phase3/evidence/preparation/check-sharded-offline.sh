#!/usr/bin/env bash
set -Eeuo pipefail
BASE=$(cd -- "$(dirname -- "$0")/.." && pwd -P)
DIR="$BASE/repo/backend/services/yjs-codec/scripts/sharded"
NODE="$BASE/tools/node22/bin/node"
for f in "$DIR"/*.mjs; do "$NODE" --check "$f"; done
"$NODE" --max-old-space-size=192 --test "$DIR/candidate.test.mjs"
"$NODE" --max-old-space-size=128 --test "$DIR/lifecycle.test.mjs"
