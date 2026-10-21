#!/usr/bin/env bash
set -Eeuo pipefail
BASE=$(cd -- "$(dirname -- "$0")/.." && pwd -P)
CANDIDATE="$BASE/tools/phase3-batching-candidate"
NODE="$BASE/tools/node22/bin/node"
export SHARDED_CODEC_ROOT="$BASE/repo/backend/services/yjs-codec"
for f in receive-batcher.mjs worker.mjs receive-batcher.test.mjs; do "$NODE" --check "$CANDIDATE/$f"; done
"$NODE" --max-old-space-size=128 --test "$CANDIDATE/receive-batcher.test.mjs"
