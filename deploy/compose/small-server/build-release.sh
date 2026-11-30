#!/usr/bin/env bash
# Run in a clean Linux x86_64 checkout; build sequentially, never launch the stack.
set -euo pipefail
root=$(cd "$(dirname "$0")/../../.." && pwd)
cd "$root"
[[ "$(uname -s)" = Linux && "$(uname -m)" = x86_64 ]] || { echo 'Linux x86_64 required (WSL is supported).'; exit 1; }
for command in git docker python3; do command -v "$command" >/dev/null; done
git diff --quiet && git diff --cached --quiet || { echo 'Commit source changes before packaging.'; exit 1; }
[[ -z "$(git ls-files --others --exclude-standard)" ]] || { echo 'Untracked source files exist; use a clean checkout.'; exit 1; }
revision=$(git rev-parse HEAD)
out="$root/.release/$revision"
[[ ! -e "$out" ]] || { echo "Output already exists: $out"; exit 1; }
mkdir -p "$out/codec" "$out/frontend" "$out/deploy"
builder_uid=$(id -u):$(id -g)
common=(--rm --user "$builder_uid" -e HOME=/tmp -v "$root:/src" -w /src)
docker run "${common[@]}" -e MAVEN_OPTS=-Xmx768m eclipse-temurin:21-jdk-jammy \
  bash -c 'bash backend/services/core-service/mvnw -B -Dmaven.repo.local=/src/.release/m2 -DskipTests package'
cp backend/services/core-service/target/core-service-*.jar "$out/core.jar"
cp backend/services/collaboration-service/target/collaboration-service-*.jar "$out/collaboration.jar"
docker run "${common[@]}" -e NODE_OPTIONS=--max-old-space-size=2048 node:22-bookworm-slim \
  sh -c 'cd frontend/web && npm ci && npm run build'
cp -a frontend/web/dist/. "$out/frontend/"
docker run "${common[@]}" -e RELEASE_OUT="/src/.release/$revision/codec" node:22-bookworm-slim \
  sh -c 'cd backend/services/yjs-codec && npm ci && npm run build && cd /src && node deploy/compose/small-server/build-codec.mjs "$RELEASE_OUT"'
docker run "${common[@]}" -e CARGO_HOME=/src/.release/cargo -e CARGO_BUILD_JOBS=1 -e CARGO_PROFILE_RELEASE_DEBUG=0 \
  rust:1.99-bookworm bash -c 'cd backend/services/chat-service && cargo build --release --locked -j 1'
cp backend/services/chat-service/target/release/chat-service "$out/chat-service"
chmod 755 "$out/chat-service"
find deploy/compose/small-server -maxdepth 1 -type f ! -name '.env*' -exec cp {} "$out/deploy/" \;
cp deploy/compose/small-server/.env.example "$out/deploy/"
cp LICENSE VERSION "$out/"
python3 - "$out" "$revision" <<'PY'
import hashlib, json, pathlib, sys
out = pathlib.Path(sys.argv[1])
files = {str(p.relative_to(out)): hashlib.sha256(p.read_bytes()).hexdigest()
         for p in sorted(out.rglob('*')) if p.is_file()}
(out / 'release-manifest.json').write_text(json.dumps({'version': (out / 'VERSION').read_text().strip(), 'sourceCommit': sys.argv[2], 'platform': 'linux-x86_64', 'files': files}, indent=2) + '\n')
PY
tar -czf ".release/concordia-$revision-linux-x86_64.tar.gz" -C "$out" .
sha256sum ".release/concordia-$revision-linux-x86_64.tar.gz"
echo 'Build complete. Compilation is not a substitute for the release acceptance tests.'
