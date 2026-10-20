#!/usr/bin/env bash
set -Eeuo pipefail
BASE=${CONCORDIA_TEST_ROOT:?Set dedicated task root}
make -C "$BASE/tools/service-src/redis-8.10.1/src" -j1 MALLOC=libc BUILD_TLS=no OPTIMIZATION=-O2 REDIS_CFLAGS= REDIS_LDFLAGS= PREFIX="$BASE/tools/redis" install
export PATH="$BASE/tools/parser-tools/usr/bin:$PATH"
export BISON_PKGDATADIR="$BASE/tools/parser-tools/usr/share/bison"
export M4="$BASE/tools/parser-tools/usr/bin/m4"
cd "$BASE/tools/service-src/postgresql-18.6"
./configure --prefix="$BASE/tools/postgres" --without-readline --without-icu --without-zlib --without-lz4 --without-zstd
make -j1
make install
