#!/usr/bin/env python3
"""Exercise the deployment script's actual web helper using private local files only."""
import hashlib
import json
import os
from pathlib import Path
import re
import stat
import subprocess
import sys
import tempfile
import unittest


SCRIPT = Path(__file__).with_name('deploy-app-release.sh')
MATCH = re.search(r"web_files\(\) \{.*?<<'PY'\n(.*?)\nPY\n\}", SCRIPT.read_text(), re.S)
if MATCH is None:
    raise RuntimeError('Cannot locate the deployment script web_files helper')
HELPER = MATCH.group(1)
DOCUMENT_DIRS = ('ai-delivery', 'ai-developer', 'authority-boundaries', 'operations',
                 'performance', 'runtime-security', 'trading-boundaries')

# Interrupt an actual atomic file replacement. No Docker, network or deploy shell executes.
RUNNER = '''import os, sys
source = sys.stdin.read()
count = 0
real_replace = os.replace
stop = int(os.environ.get('FINCORE_TEST_INTERRUPT_REPLACE', '0'))
def interrupted_replace(source, target):
    global count
    count += 1
    if count == stop:
        raise InterruptedError('simulated interrupted file replacement')
    return real_replace(source, target)
os.replace = interrupted_replace
exec(compile(source, 'deployment-web-helper', 'exec'))
'''


class DeploymentWebFilesTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory(prefix='fincore-deploy-web-')
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve()  # /var is a symlink on macOS.
        self.release, self.web, self.backup = (self.root / name for name in ('release', 'live', 'backup'))
        for directory in (self.release, self.web, self.backup):
            directory.mkdir(mode=0o700)
        self.web.chmod(0o755)
        self.web_inode = self.web.stat().st_ino
        self.assets = {'index.html': b'new homepage',
                       '_next/static/new-build/chunks/runtime.js': b'new immutable JavaScript'}
        self.write(self.web / 'index.html', b'old homepage')
        self.write(self.web / 'release.json', b'{"releaseId":"old"}\n')
        self.history = '_next/static/old-build/chunks/previous.js'
        self.write(self.web / self.history, b'historical immutable JavaScript')
        for directory in DOCUMENT_DIRS:
            existing = directory + '/manual.txt'
            self.write(self.web / existing, ('old ' + directory).encode(), 0o640)
            self.assets[existing] = ('new ' + directory).encode()
            self.assets[directory + '/new-guide/deep/download.json'] = ('download ' + directory).encode()
        for name, content in self.assets.items():
            self.write(self.release / 'web' / name, content)
        self.write(self.release / 'release.json', json.dumps({
            'releaseId': 'new',
            'webAssets': {name: hashlib.sha256(content).hexdigest() for name, content in self.assets.items()},
        }).encode())
        self.original = self.snapshot()

    @staticmethod
    def write(path, content, mode=0o644):
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(content)
        path.chmod(mode)

    def snapshot(self):
        return {str(path.relative_to(self.web)): (path.read_bytes(), stat.S_IMODE(path.stat().st_mode))
                for path in self.web.rglob('*') if path.is_file()}

    def helper(self, action, interrupt=0, success=True):
        result = subprocess.run(
            [sys.executable, '-B', '-c', RUNNER, action, str(self.release), str(self.web), str(self.backup)],
            input=HELPER, text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            env={**os.environ, 'FINCORE_TEST_INTERRUPT_REPLACE': str(interrupt)},
            umask=0o077, timeout=10,
        )
        if success:
            self.assertEqual(result.returncode, 0, result.stderr)
        else:
            self.assertNotEqual(result.returncode, 0)
        return result

    def assert_restored(self):
        self.assertEqual(self.snapshot(), self.original)
        self.assertEqual(self.web.stat().st_ino, self.web_inode)
        self.assertFalse(list(self.web.rglob('.fincore-release-*')))

    def test_all_seven_document_trees_and_metadata_restore_completely(self):
        self.helper('backup')
        self.helper('install')
        for name, content in self.assets.items():
            self.assertEqual((self.web / name).read_bytes(), content, name)
        self.assertEqual((self.web / 'release.json').read_bytes(), (self.release / 'release.json').read_bytes())
        self.assertEqual((self.web / self.history).read_bytes(), self.original[self.history][0])
        self.helper('rollback')
        self.assert_restored()

    def test_new_parent_directories_remain_publicly_readable_under_private_umask(self):
        self.helper('backup')
        self.helper('install')
        for name in self.assets:
            target = self.web / name
            self.assertEqual(stat.S_IMODE(target.stat().st_mode), 0o644, name)
            for parent in target.parents:
                if parent == self.web:
                    break
                if 'new-guide' in parent.parts or 'new-build' in parent.parts:
                    self.assertEqual(stat.S_IMODE(parent.stat().st_mode), 0o755, str(parent))
        self.assertEqual(self.web.stat().st_ino, self.web_inode)

    def test_interrupted_install_is_atomic_and_fully_recoverable(self):
        self.helper('backup')
        self.helper('install', interrupt=3, success=False)
        for name, (content, _) in self.snapshot().items():
            candidates = [self.original[name][0]] if name in self.original else []
            if name in self.assets:
                candidates.append(self.assets[name])
            if name == 'release.json':
                candidates.append((self.release / 'release.json').read_bytes())
            self.assertIn(content, candidates, name)
        self.assertFalse(list(self.web.rglob('.fincore-release-*')))
        self.helper('rollback')
        self.assert_restored()

    def test_interrupted_rollback_can_resume_without_losing_original_files(self):
        self.helper('backup')
        self.helper('install')
        self.helper('rollback', interrupt=2, success=False)
        self.assertFalse(list(self.web.rglob('.fincore-release-*')))
        self.helper('rollback')
        self.assert_restored()
        self.helper('rollback')
        self.assert_restored()

    def test_symlink_target_is_rejected_without_overwriting_outside_file(self):
        self.helper('backup')
        outside = self.root / 'outside-private.txt'
        outside.write_bytes(b'outside must survive')
        target = self.web / 'operations/new-guide/deep/download.json'
        target.parent.mkdir(parents=True)
        target.symlink_to(outside)
        result = self.helper('install', success=False)
        self.assertIn('符号链接', result.stderr)
        self.assertEqual(outside.read_bytes(), b'outside must survive')

    def test_publishing_snapshot_has_no_unverified_candidate_identity_and_restores_old_snapshot(self):
        old = b'{"schemaVersion":1,"status":"verified","releaseId":"old"}\n'
        self.write(self.web / 'deployment.json', old, 0o640)
        self.original = self.snapshot()
        self.helper('backup')
        self.assertTrue(json.loads((self.backup / 'web-restore.json').read_text())['deployment.json'])
        self.helper('publishing')
        publishing = (self.web / 'deployment.json').read_bytes()
        self.assertEqual(json.loads(publishing), {'schemaVersion': 1, 'status': 'publishing'})
        self.assertEqual(stat.S_IMODE((self.web / 'deployment.json').stat().st_mode), 0o644)
        self.helper('install')
        self.assertEqual((self.web / 'deployment.json').read_bytes(), publishing)
        self.helper('rollback')
        self.assert_restored()

    def test_rollback_removes_runtime_snapshot_when_previous_release_had_none(self):
        self.helper('backup')
        self.assertFalse(json.loads((self.backup / 'web-restore.json').read_text())['deployment.json'])
        self.helper('publishing')
        self.helper('install')
        self.assertEqual(json.loads((self.web / 'deployment.json').read_text()),
                         {'schemaVersion': 1, 'status': 'publishing'})
        self.helper('rollback')
        self.assert_restored()
        self.assertFalse((self.web / 'deployment.json').exists())

    def test_install_does_not_overwrite_existing_verified_runtime_snapshot(self):
        old = b'{"schemaVersion":1,"status":"verified","releaseId":"old"}\n'
        self.write(self.web / 'deployment.json', old)
        self.original = self.snapshot()
        self.helper('backup')
        self.helper('install')
        self.assertEqual((self.web / 'deployment.json').read_bytes(), old)
        self.helper('rollback')
        self.assert_restored()

    def test_interrupted_publishing_is_atomic_and_old_snapshot_is_recoverable(self):
        old = b'{"schemaVersion":1,"status":"verified","releaseId":"old"}\n'
        self.write(self.web / 'deployment.json', old)
        self.original = self.snapshot()
        self.helper('backup')
        result = self.helper('publishing', interrupt=1, success=False)
        self.assertIn('simulated interrupted file replacement', result.stderr)
        self.assertEqual((self.web / 'deployment.json').read_bytes(), old)
        self.assertFalse(list(self.web.rglob('.fincore-release-*')))
        self.helper('rollback')
        self.assert_restored()

    def test_content_only_rollback_keeps_runtime_unverified_when_old_app_is_unavailable(self):
        old = b'{"schemaVersion":1,"status":"verified","releaseId":"old"}\n'
        self.write(self.web / 'deployment.json', old)
        self.helper('backup')
        self.helper('publishing')
        self.helper('install')
        self.helper('rollback-content')
        self.assertEqual((self.web / 'index.html').read_bytes(), self.original['index.html'][0])
        self.assertEqual(json.loads((self.web / 'deployment.json').read_text()),
                         {'schemaVersion': 1, 'status': 'publishing'})


if __name__ == '__main__':
    unittest.main()
