import contextlib
import io
import subprocess
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest.mock import patch

import check_signing as check


class SigningCheck(unittest.TestCase):
    def test_detect_literals_without_disclosing_values(self):
        marker = 'SYNTHETIC_ONLY'
        samples = ['-storepass ', 'keyPassword=', '| `storePassword` | `',
                   'storePassword "', "getProperty('keyPassword', '"]
        for prefix in samples:
            data = (prefix + marker + "'").encode()
            hits = list(check.inspect_file('example.md', len(data), lambda: data))
            self.assertTrue(hits, prefix)
            self.assertNotIn(marker, repr(hits))

    def test_references_not_literals(self):
        data = b"storePassword props.getProperty('storePassword')\nkeyPassword=\n-storepass:env PASS\n"
        self.assertEqual(list(check.inspect_file('app.gradle', len(data), lambda: data)), [])

    def test_zip_paths_and_content(self):
        stream = io.BytesIO()
        with zipfile.ZipFile(stream, 'w') as z:
            z.writestr('src/ok.md', 'example')
            z.writestr('src/keys/a.JKS', 'dummy')
            z.writestr('src\\KEYSTORE.properties', 'dummy')
            z.writestr('src/.git/config', 'dummy')
            z.writestr('src/readme.md', 'a\nkeyPassword=SYNTHETIC_ONLY')
            z.writestr('../outside', 'dummy')
        hits = list(check.archive(stream))
        self.assertEqual(len(hits), 5)
        self.assertIn(('src/readme.md', 2, 'password literal'), hits)
        self.assertNotIn('SYNTHETIC_ONLY', repr(hits))

    def test_bad_zip_fails_closed(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / 'broken.zip'
            path.write_bytes(b'not a zip')
            with patch.object(sys, 'argv', ['check', '--zip', str(path)]), contextlib.redirect_stderr(io.StringIO()):
                self.assertEqual(check.main(), 2)

    def test_ignored_local_material_and_retained_history(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp).resolve()
            def git(*args):
                subprocess.run(['git', '-C', str(root), *args], check=True, stdout=subprocess.DEVNULL)
            git('init', '-q')
            (root / 'test.jks').write_bytes(b'not a real key')
            git('add', 'test.jks')
            git('-c', 'user.name=Test', '-c', 'user.email=test@example.invalid', 'commit', '--no-gpg-sign', '-qm', 'fixture')
            (root / '.gitignore').write_text('*.jks\n')
            self.assertTrue(list(check.worktree(root)))
            git('rm', '--cached', 'test.jks')
            self.assertEqual(list(check.worktree(root)), [])
            self.assertEqual([x[0] for x in check.history(root)], ['test.jks'])
            self.assertTrue((root / 'test.jks').exists())


if __name__ == '__main__':
    unittest.main()
