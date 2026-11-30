#!/usr/bin/env python3
"""Initialize once; a rerun verifies the existing password without resetting it."""
import json
from pathlib import Path
import urllib.error
import urllib.parse
import urllib.request

env = dict(line.split('=', 1) for line in Path('/opt/concordia/shared/runtime.env').read_text().splitlines() if '=' in line and not line.startswith('#'))
base = 'http://127.0.0.1:18848/nacos'

def post(path, data):
    request = urllib.request.Request(base + path, data=urllib.parse.urlencode(data).encode(), method='POST')
    with urllib.request.urlopen(request, timeout=15) as response:
        return json.load(response)

try:
    reply = post('/v3/auth/user/admin', {'password': env['NACOS_ADMIN_PASSWORD']})
    if not isinstance(reply.get('data', reply), dict):
        raise ValueError('Unexpected initialization response')
except urllib.error.HTTPError as error:
    # The first call may have completed before an interrupted installer resumed.
    if error.code not in (400, 403, 409):
        raise SystemExit('Nacos initialization failed, HTTP ' + str(error.code)) from None
try:
    reply = post('/v3/auth/user/login', {'username': 'nacos', 'password': env['NACOS_ADMIN_PASSWORD']})
    if not reply.get('data', reply).get('accessToken'):
        raise ValueError('Missing access token')
except (urllib.error.URLError, ValueError, AttributeError):
    raise SystemExit('Nacos administrator login verification failed; inspect private configuration. No credentials printed.') from None
print('Nacos console administrator verified.')
