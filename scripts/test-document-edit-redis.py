"""Functional lease/fencing checks against loopback Redis, isolated random keys only.
Usage: REDIS_PASSWORD=... python test-document-edit-redis.py lease.lua append.lua [port]
No server flushes, key scans, production document IDs or load generation.
"""
import os, socket, sys, uuid, time
from pathlib import Path

sock = socket.create_connection(('127.0.0.1', int(sys.argv[3]) if len(sys.argv) > 3 else 16379), 5)
stream = sock.makefile('rb')
def read():
    line = stream.readline(); kind, rest = line[:1], line[1:-2]
    if kind == b'-': raise RuntimeError(rest.decode())
    if kind == b':': return int(rest)
    if kind == b'+': return rest.decode()
    if kind == b'$':
        n = int(rest)
        if n == -1: return None
        value = stream.read(n); stream.read(2); return value.decode()
    if kind == b'*': return [read() for _ in range(int(rest))]
    raise RuntimeError('Invalid Redis reply')
def command(*args):
    values = [str(a).encode() for a in args]
    sock.sendall(b'*' + str(len(values)).encode() + b'\r\n' + b''.join(b'$' + str(len(v)).encode() + b'\r\n' + v + b'\r\n' for v in values))
    return read()
if os.environ.get('REDIS_PASSWORD'): command('AUTH', os.environ['REDIS_PASSWORD'])
prefix = 'ccw:edit-test:' + str(uuid.uuid4()) + ':{doc:1}:'
keys = [prefix + s for s in ['updates','head','dedup','generation','edit:agent','edit:humans']]
lease_script, append_script = [Path(p).read_text(encoding='utf8') for p in sys.argv[1:3]]
def lease(action, owner='1:a', mode='AGENT'):
    return command('EVAL', lease_script, 3, keys[4],keys[5],keys[3],action,owner,mode)
def append(identity='', head='', seq='1'):
    return command('EVAL', append_script, 5, *keys[:5], '123e4567-e89b-12d3-a456-426614174000',seq,'a'*64,'payload','epoch',identity,head)
checks = 0
def check(value, expected):
    global checks
    assert value == expected, (value, expected); checks += 1
try:
    command('SET', keys[1], '0'); command('SET', keys[3], 'epoch')
    check(lease('acquire','1:h','HUMAN')[0], 'HUMAN')
    check(lease('acquire','2:h','HUMAN')[0], 'HUMAN')
    check(lease('acquire')[0], 'FILE_EDIT_BUSY')
    lease('release','1:h'); lease('release','2:h')
    check(lease('acquire')[0], 'AGENT')
    check(lease('acquire','2:h','HUMAN')[0], 'FILE_EDIT_BUSY')
    check(lease('acquire','2:a')[0], 'FILE_EDIT_BUSY')
    check(lease('check','2:a')[0], 'FILE_EDIT_LEASE_LOST')
    check(append()[0], 'FILE_EDIT_BUSY')
    check(append('wrong','0')[0], 'FILE_EDIT_LEASE_LOST')
    check(append('1:a','99')[0], 'DOCUMENT_VERSION_CONFLICT')
    check(command('GET',keys[1]), '0')
    check(append('1:a','0'), ['APPENDED','1'])
    check(append('1:a','0'), ['DUPLICATE','1'])
    lease('release','2:a')
    check(lease('check')[0], 'AGENT')
    check(lease('renew')[0], 'AGENT')
    command('PEXPIRE',keys[4],1); time.sleep(.02)
    check(lease('renew')[0], 'FILE_EDIT_LEASE_LOST')
    check(append('1:a','1','2')[0], 'FILE_EDIT_LEASE_LOST')
    check(append('','','2'), ['APPENDED','2'])
    lease('acquire','3:h','HUMAN'); command('ZADD',keys[5],1,'3:h')
    check(lease('renew','3:h')[0], 'FILE_EDIT_LEASE_LOST')
    check(lease('acquire')[0], 'AGENT')
    command('SET',keys[3],'DELETED')
    check(lease('check')[0], 'DOCUMENT_NOT_ACCESSIBLE')
    check(append('1:a','2','3')[0], 'DOCUMENT_DELETED')
    print(f'PASS {checks} isolated real-Redis lease and atomic append checks')
finally:
    command('DEL',*keys); stream.close(); sock.close()
