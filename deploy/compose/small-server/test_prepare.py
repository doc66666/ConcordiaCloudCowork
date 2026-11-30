"""No Docker/root needed: installation input and artifact integrity checks."""
import hashlib
import json
from pathlib import Path
import tempfile
import unittest

from prepare import validate_host, verify_release

class PrepareTests(unittest.TestCase):
    def test_hosts(self):
        for host in ('collab.example.com', '203.0.113.10'):
            validate_host(host)
        for host in ('https://example.com', 'example.com/path', 'example.com:443',
                     'evil\nKEY=value', 'bad..example', '-bad.example', 'localhost'):
            with self.subTest(host=host), self.assertRaises(ValueError):
                validate_host(host)

    def test_manifest_integrity_and_paths(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder).resolve()
            names = ['core.jar', 'collaboration.jar', 'chat-service', 'codec/server.mjs',
                     'codec/worker.mjs', 'frontend/index.html']
            files = {}
            for name in names:
                path = root / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(b'fixture')
                files[name] = hashlib.sha256(b'fixture').hexdigest()
            manifest = {'sourceCommit': 'a' * 40, 'files': files}
            target = root / 'release-manifest.json'
            def save():
                target.write_text(json.dumps(manifest))
            save()
            verify_release(root)
            (root / 'core.jar').write_bytes(b'corrupted')
            with self.assertRaises(ValueError):
                verify_release(root)
            (root / 'core.jar').write_bytes(b'fixture')
            files['../outside'] = 'a' * 64
            save()
            with self.assertRaises(ValueError):
                verify_release(root)
            del files['../outside']
            del files['chat-service']
            save()
            with self.assertRaises(ValueError):
                verify_release(root)

if __name__ == '__main__':
    unittest.main()
