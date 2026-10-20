#!/usr/bin/env bash
set -Eeuo pipefail
BASE=${CONCORDIA_TEST_ROOT:?Set dedicated task root}
export PATH="$BASE/tools/parser-tools/usr/bin:$PATH"
export BISON_PKGDATADIR="$BASE/tools/parser-tools/usr/share/bison"
export M4="$BASE/tools/parser-tools/usr/bin/m4"
make -C "$BASE/tools/service-src/postgresql-18.6/contrib/ltree" -j1
make -C "$BASE/tools/service-src/postgresql-18.6/contrib/ltree" install
"$BASE/tools/phase.sh" core-package
"$BASE/tools/phase.sh" collaboration-package
