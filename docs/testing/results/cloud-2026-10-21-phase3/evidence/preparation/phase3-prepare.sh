#!/usr/bin/env bash
set -Eeuo pipefail
BASE=${CONCORDIA_TEST_ROOT:?}
export PATH="$BASE/tools/parser-tools/usr/bin:$PATH"
export BISON_PKGDATADIR="$BASE/tools/parser-tools/usr/share/bison"
export M4="$BASE/tools/parser-tools/usr/bin/m4"
cd "$BASE/tools/service-src/postgresql-18.6"
make -j3
make install
"$BASE/tools/phase.sh" codec-deps
"$BASE/tools/phase.sh" codec-typecheck
"$BASE/tools/phase.sh" collaboration-compile
"$BASE/tools/check-sharded-offline.sh"
