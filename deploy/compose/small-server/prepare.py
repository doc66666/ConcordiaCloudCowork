#!/usr/bin/env python3
"""Configure a fresh /opt/concordia installation. Does not start services."""
import argparse
import base64
import hashlib
import ipaddress
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import subprocess
import sys

BASE = Path('/opt/concordia')

def validate_host(host):
    try:
        ipaddress.IPv4Address(host)
        return
    except ValueError:
        pass
    if len(host) > 253 or not re.fullmatch(r'[A-Za-z0-9](?:[A-Za-z0-9.-]*[A-Za-z0-9])?', host):
        raise ValueError('PUBLIC_HOST must be an IPv4 address or DNS hostname, without scheme, path or port')
    if '.' not in host or any(not re.fullmatch(r'[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?', label) for label in host.split('.')):
        raise ValueError('Use a public DNS hostname or IPv4 address')

def verify_release(release):
    manifest = json.loads((release / 'release-manifest.json').read_text())
    if not re.fullmatch(r'[a-f0-9]{40}', manifest['sourceCommit']):
        raise ValueError('Invalid source commit')
    required = {'core.jar', 'collaboration.jar', 'chat-service', 'codec/server.mjs', 'codec/worker.mjs', 'frontend/index.html'}
    if not required.issubset(manifest['files']):
        raise ValueError('Release manifest is missing required artifacts')
    for name, digest in manifest['files'].items():
        path = (release / name).resolve()
        if not path.is_relative_to(release) or hashlib.sha256(path.read_bytes()).hexdigest() != digest:
            raise ValueError('Release checksum/path validation failed: ' + name)

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--host', required=True)
    parser.add_argument('--release', required=True, type=Path)
    parser.add_argument('--check', action='store_true', help='Verify host/artifact hashes only; writes nothing')
    args = parser.parse_args()
    validate_host(args.host)
    release = args.release.resolve()
    verify_release(release)
    if args.check:
        print('Host and release checksums valid; no configuration written.')
        return
    if sys.platform != 'linux' or os.geteuid() != 0:
        raise ValueError('Run on Linux with sudo')
    if any(char.isspace() for char in str(release)) or not release.is_relative_to(BASE / 'releases'):
        raise ValueError('Release must be under /opt/concordia/releases, without whitespace')
    if (BASE / 'shared/runtime.env').exists() or (BASE / 'current').exists() or (BASE / 'current').is_symlink() or (BASE / 'shared/keys').exists():
        raise ValueError('Existing installation found; do not regenerate secrets. Follow the upgrade guide.')
    subprocess.run(['openssl', 'version'], check=True, stdout=subprocess.DEVNULL)
    for name in ('shared', 'compose', 'bin', 'backups'):
        (BASE / name).mkdir(parents=True, exist_ok=True)
    # App UID 10001 must traverse the release directory and read the private key.
    (BASE / 'shared').chmod(0o755)
    keys = BASE / 'shared/keys'
    keys.mkdir(mode=0o750)
    os.chown(keys, 0, 10001)
    private = keys / 'jwt-private.pem'
    old_umask = os.umask(0o077)
    try:
        subprocess.run(['openssl', 'genpkey', '-algorithm', 'RSA', '-pkeyopt', 'rsa_keygen_bits:3072', '-out', str(private)], check=True, stderr=subprocess.DEVNULL)
        subprocess.run(['openssl', 'pkey', '-in', str(private), '-pubout', '-out', str(keys / 'jwt-public.pem')], check=True)
        values = {name: secrets.token_hex(32) for name in (
            'POSTGRES_ADMIN_PASSWORD', 'CORE_DB_PASSWORD', 'COLLAB_DB_PASSWORD', 'CHAT_DB_PASSWORD',
            'REDIS_PASSWORD', 'FILE_STORAGE_SECRET_KEY', 'INTERNAL_SERVICE_TOKEN', 'CHAT_INTERNAL_TOKEN',
            'YJS_CODEC_TOKEN', 'NACOS_AUTH_IDENTITY_VALUE', 'NACOS_ADMIN_PASSWORD')}
        values.update(PUBLIC_HOST=args.host, RELEASE_DIR=str(BASE / 'current'), SHARED_DIR=str(BASE / 'shared'),
                      FILE_STORAGE_ACCESS_KEY='concordia-app', NACOS_AUTH_IDENTITY_KEY='concordia-identity',
                      NACOS_AUTH_TOKEN=base64.b64encode(secrets.token_bytes(48)).decode())
        with (BASE / 'shared/runtime.env').open('x') as handle:
            handle.write(''.join(f'{key}={value}\n' for key, value in values.items()))
    finally:
        os.umask(old_umask)
    for key in keys.iterdir():
        os.chown(key, 0, 10001)
        key.chmod(0o640)
    source = Path(__file__).resolve().parent
    for name in ('compose.yml', 'init-db.sh', 'broker.conf', 'rmq-proxy.json', 'Caddyfile'):
        shutil.copyfile(source / name, BASE / 'compose' / name)
        (BASE / 'compose' / name).chmod(0o644)
    for name in ('health.sh', 'backup.sh', 'first-start.sh', 'init-nacos.py'):
        shutil.copyfile(source / name, BASE / 'bin' / name)
        (BASE / 'bin' / name).chmod(0o755)
    wrapper = BASE / 'bin/ccw-compose'
    wrapper.write_text('#!/usr/bin/env bash\nset -euo pipefail\nexec docker compose --env-file /opt/concordia/shared/runtime.env -f /opt/concordia/compose/compose.yml "$@"\n')
    wrapper.chmod(0o755)
    (BASE / 'current').symlink_to(release, target_is_directory=True)
    print('Configuration created. Credentials remain in root-only runtime.env. Next: sudo /opt/concordia/bin/first-start.sh')

if __name__ == '__main__':
    try:
        main()
    except (ValueError, OSError, KeyError, subprocess.CalledProcessError) as error:
        sys.exit(str(error))
