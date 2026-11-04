"""在临时目录和内存 HTTP 替身中验证拒绝路径；不访问 GitHub、服务器或金融写接口。"""
import copy
import hashlib
import importlib.util
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
from datetime import datetime, timezone, timedelta
import zipfile

spec = importlib.util.spec_from_file_location('gate', Path(__file__).with_name('verify-release.py'))
gate = importlib.util.module_from_spec(spec)
spec.loader.exec_module(gate)


class Response(io.BytesIO):
    status = 200


class ReleaseGateTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name).resolve() / 'release'
        self.root.mkdir()
        self.commit = 'a' * 40
        self.jar = b'CI verified application bytes'
        self.assets = {'index.html': b'<script src="/_next/app.js"></script>',
                       '_next/app.js': b'current JavaScript', 'operations/runbook.md': b'readme'}
        digest = lambda value: hashlib.sha256(value).hexdigest()
        self.release = {'repository': gate.REPOSITORY, 'backendCommit': self.commit,
                        'frontendCommit': self.commit, 'ciUrl': 'https://github.com/' + gate.REPOSITORY + '/actions/runs/123',
                        'provenance': {'sourceCommit': self.commit, 'workflowPath': gate.WORKFLOW,
                                       'runId': 123, 'runAttempt': 2},
                        'backendJarSha256': digest(self.jar), 'applicationSha256': digest(self.jar),
                        'webIndexSha256': digest(self.assets['index.html']),
                        'webAssets': {k: digest(v) for k, v in self.assets.items()}}
        files = {'app.jar': self.jar, 'release.json': json.dumps(self.release).encode(),
                 'Dockerfile.release': b'FROM verified\nCOPY app.jar /app/app.jar\n',
                 '.dockerignore': b'*\n!app.jar\n!Dockerfile.release\n'}
        files.update({'web/' + k: v for k, v in self.assets.items()})
        files['SHA256SUMS'] = ''.join(digest(v) + '  ' + k + '\n' for k, v in sorted(files.items())).encode()
        archive = self.root / 'ci-artifact.zip'
        with zipfile.ZipFile(archive, 'w') as z:
            for name, data in files.items():
                z.writestr(name, data)
                path = self.root / name
                path.parent.mkdir(exist_ok=True, parents=True)
                path.write_bytes(data)
        self.original_zip_hash = gate.file_digest(archive)
        (self.root / 'ci-artifact.json').write_text('{"artifactId":456}')
        self.run = {'id': 123, 'head_sha': self.commit, 'head_branch': 'main', 'event': 'push',
                    'path': gate.WORKFLOW, 'run_attempt': 2, 'status': 'completed', 'conclusion': 'success',
                    'repository': {'full_name': gate.REPOSITORY},
                    'head_repository': {'full_name': gate.REPOSITORY},
                    'run_started_at': '2026-11-04T02:00:00Z'}
        self.artifact = {'id': 456, 'name': gate.ARTIFACT_NAME, 'expired': False,
                         'workflow_run': {'id': 123, 'head_sha': self.commit},
                         'created_at': '2026-11-04T02:05:00Z',
                         'digest': 'sha256:' + self.original_zip_hash}
        self.head = {'ref': 'refs/heads/main', 'object': {'sha': self.commit}}
        self.calls = []

    def api(self, path):
        self.calls.append(path)
        return copy.deepcopy({'git/ref/heads/main': self.head,
                              'actions/runs/123': self.run, 'actions/artifacts/456': self.artifact}[path])

    def verify(self):
        return gate.validate_bundle(self.root, self.api)

    def test_valid_full_release_is_bound_to_official_zip(self):
        release, evidence = self.verify()
        self.assertEqual(evidence['commit'], self.commit)
        self.assertEqual(evidence['webFiles'], 3)
        self.assertEqual(evidence['artifactZipSha256'], self.original_zip_hash)
        self.assertEqual(len(self.calls), 3)

    def test_self_reported_commit_or_jar_cannot_replace_ci_bytes(self):
        path = self.root / 'release.json'
        self.release['applicationSha256'] = 'f' * 64
        path.write_text(json.dumps(self.release))
        with self.assertRaisesRegex(gate.GateError, '解压输入被修改'):
            self.verify()

    def test_frontend_only_or_main_advance_is_rejected(self):
        self.head['object']['sha'] = 'b' * 40
        with self.assertRaisesRegex(gate.GateError, '当前 GitHub main'):
            self.verify()
        self.head['object']['sha'] = self.commit
        self.release['frontendCommit'] = 'b' * 40
        with self.assertRaisesRegex(gate.GateError, '前后端提交不一致'):
            gate.github_identity(self.release, {'artifactId': 456}, self.api)

    def test_wrong_ci_identity_and_unsuccessful_workflows_are_rejected(self):
        for field, wrong in [('head_branch', 'dev'), ('event', 'pull_request'), ('path', 'other.yml'),
                             ('run_attempt', 1), ('status', 'in_progress'), ('conclusion', 'failure'),
                             ('head_sha', 'c' * 40), ('repository', {'full_name': 'attacker/repo'}),
                             ('head_repository', {'full_name': 'attacker/repo'})]:
            with self.subTest(field=field):
                original = copy.deepcopy(self.run)
                self.run[field] = wrong
                with self.assertRaises(gate.GateError):
                    self.verify()
                self.run = original

    def test_wrong_expired_or_old_attempt_artifact_is_rejected(self):
        for field, wrong in [('name', 'fincore-verified-application'), ('expired', True),
                             ('workflow_run', {'id': 999, 'head_sha': self.commit}),
                             ('created_at', '2026-11-04T01:00:00Z'), ('digest', '')]:
            with self.subTest(field=field):
                original = copy.deepcopy(self.artifact)
                self.artifact[field] = wrong
                with self.assertRaises(gate.GateError):
                    self.verify()
                self.artifact = original

    def test_official_zip_digest_cannot_be_replaced_by_receipt(self):
        (self.root / 'ci-artifact.zip').write_bytes(b'forged artifact')
        (self.root / 'ci-artifact.json').write_text(json.dumps({'artifactId': 456, 'digest': 'forged'}))
        with self.assertRaisesRegex(gate.GateError, 'GitHub 摘要不一致'):
            self.verify()

    def test_missing_or_old_javascript_is_rejected(self):
        js = self.root / 'web/_next/app.js'
        js.write_bytes(b'previous version')
        with self.assertRaisesRegex(gate.GateError, '解压输入被修改'):
            self.verify()
        js.unlink()
        with self.assertRaisesRegex(gate.GateError, '漏文件'):
            self.verify()

    def test_untracked_files_and_symlinks_are_rejected(self):
        extra = self.root / 'unreviewed.sh'
        extra.write_text('echo nope')
        with self.assertRaisesRegex(gate.GateError, '混入'):
            self.verify()
        extra.unlink()
        extra.symlink_to(self.root / 'app.jar')
        with self.assertRaisesRegex(gate.GateError, '符号链接'):
            self.verify()

    def test_zip_paths_duplicates_and_symlinks_are_rejected(self):
        for name, mode in [('../app.jar', 0), ('/tmp/file', 0), ('web/../file', 0),
                           ('web\\file', 0), ('link', 0o120777)]:
            with self.subTest(name=name):
                buffer = io.BytesIO()
                with zipfile.ZipFile(buffer, 'w') as z:
                    entry = zipfile.ZipInfo(name)
                    entry.external_attr = mode << 16
                    z.writestr(entry, b'nope')
                buffer.seek(0)
                with zipfile.ZipFile(buffer) as z, self.assertRaises(gate.GateError):
                    gate.zip_inventory(z)

    def inspection(self):
        return {'Id': '1' * 64, 'Image': 'sha256:' + '2' * 64, 'State': {'Running': True},
                'Config': {'Labels': {'com.docker.compose.project': 'fincore-reliability-lab',
                                      'com.docker.compose.service': 'app',
                                      'org.opencontainers.image.revision': self.commit,
                                      'io.fincore.jar.sha256': self.release['backendJarSha256']}}}

    def test_runtime_jar_and_image_labels_must_both_match(self):
        image = self.inspection()
        gate.validate_runtime(self.release, image['Id'], image, self.release['backendJarSha256'])
        with self.assertRaisesRegex(gate.GateError, '运行中 JAR'):
            gate.validate_runtime(self.release, image['Id'], image, 'f' * 64)
        image['Config']['Labels']['org.opencontainers.image.revision'] = 'b' * 40
        with self.assertRaisesRegex(gate.GateError, '镜像提交号'):
            gate.validate_runtime(self.release, image['Id'], image, self.release['backendJarSha256'])
        image = self.inspection()
        image['Config']['Labels']['com.docker.compose.service'] = 'another-app'
        with self.assertRaisesRegex(gate.GateError, '本项目'):
            gate.validate_runtime(self.release, image['Id'], image, self.release['backendJarSha256'])

    def test_actual_http_assets_not_only_release_json_are_verified(self):
        web = self.root / 'web'
        (web / 'release.json').write_bytes((self.root / 'release.json').read_bytes())
        calls = []
        def fetch(url):
            calls.append(url)
            name = url.removeprefix('https://demo.invalid/') or 'index.html'
            return Response((web / name).read_bytes())
        self.assertEqual(gate.validate_online_files(self.release, self.root, web,
                                                    'https://demo.invalid', fetch), 4)
        self.assertIn('https://demo.invalid/_next/app.js', calls)
        def old_proxy(url):
            return Response(b'old script' if url.endswith('/_next/app.js') else
                            (web / (url.removeprefix('https://demo.invalid/') or 'index.html')).read_bytes())
        with self.assertRaisesRegex(gate.GateError, '公网响应'):
            gate.validate_online_files(self.release, self.root, web, 'https://demo.invalid', old_proxy)

    def test_manifest_must_cover_jar_even_if_zip_digest_is_official(self):
        path = self.root / 'SHA256SUMS'
        path.write_text(''.join(line for line in path.read_text().splitlines(keepends=True)
                                if not line.endswith('  app.jar\n')))
        self.repack()
        with self.assertRaisesRegex(gate.GateError, '清单未覆盖全部 CI 输入'):
            self.verify()

    def repack(self):
        archive = self.root / 'ci-artifact.zip'
        with zipfile.ZipFile(archive, 'w') as z:
            for p in self.root.rglob('*'):
                if p.is_file() and p.name not in gate.EXTERNAL_FILES:
                    z.write(p, str(p.relative_to(self.root)))
        self.artifact['digest'] = 'sha256:' + gate.file_digest(archive)

    def test_advancing_main_during_postflight_cannot_report_latest(self):
        refs = 0
        def advancing(path):
            nonlocal refs
            data = self.api(path)
            if path == 'git/ref/heads/main':
                refs += 1
                if refs > 1:
                    data['object']['sha'] = 'b' * 40
            return data
        image = self.inspection()
        def docker(args, **kwargs):
            if args[1] == 'inspect':
                return json.dumps([image]).encode()
            return self.release['backendJarSha256'] + '  /app/app.jar\n'
        with patch.object(gate.subprocess, 'check_output', side_effect=docker), \
                patch.object(gate, 'validate_online_files', return_value=4):
            with self.assertRaisesRegex(gate.GateError, '发布期间 GitHub main 已更新'):
                gate.postflight(self.root, image['Id'], self.root / 'web', 'https://demo.invalid', advancing)

    def status_receipt(self, now):
        return {'status': 'verified', 'commit': self.commit,
                'jarSha256': self.release['backendJarSha256'], 'ciRunId': 123, 'ciRunAttempt': 2,
                'httpsFilesMatched': 4, 'verifiedAt': (now - timedelta(seconds=1)).isoformat()}

    def test_footer_snapshot_uses_real_publication_time_and_exact_ci_attempt(self):
        self.release['releaseId'] = 'ci-123-aaaaaaa'
        now = datetime(2026, 11, 4, 4, 30, 1, tzinfo=timezone.utc)
        receipt = self.status_receipt(now)
        body = gate.deployment_snapshot(self.release, receipt, now)
        self.assertEqual(body['publishedAt'], now.isoformat())
        self.assertEqual(body['verifiedAt'], receipt['verifiedAt'])
        self.assertNotEqual(body['publishedAt'], receipt['verifiedAt'])
        self.assertEqual(body['ci']['url'], 'https://github.com/' + gate.REPOSITORY + '/actions/runs/123/attempts/2')
        self.assertEqual(set(body), {'schemaVersion', 'status', 'releaseId', 'frontendCommit',
                                    'backendCommit', 'jarSha256', 'publishedAt', 'verifiedAt', 'ci'})

    def test_old_or_inconsistent_receipts_cannot_publish_green_footer(self):
        self.release['releaseId'] = 'ci-123-aaaaaaa'
        now = datetime(2026, 11, 4, 4, 30, 1, tzinfo=timezone.utc)
        base = self.status_receipt(now)
        for field, value in [('status', 'publishing'), ('commit', 'b' * 40),
                             ('jarSha256', 'e' * 64), ('ciRunAttempt', 1), ('httpsFilesMatched', 1),
                             ('verifiedAt', (now - timedelta(minutes=3)).isoformat()),
                             ('verifiedAt', (now + timedelta(seconds=1)).isoformat())]:
            with self.subTest(field=field, value=value), self.assertRaises(gate.GateError):
                gate.deployment_snapshot(self.release, {**base, field: value}, now)

    def test_published_footer_matches_runtime_and_rejects_cache(self):
        self.release['releaseId'] = 'ci-123-aaaaaaa'
        (self.root/'release.json').write_text(json.dumps(self.release))
        now = datetime.now(timezone.utc)
        receipt = {**self.status_receipt(now), 'releaseSha256': gate.file_digest(self.root/'release.json'),
                   'appContainerId': '1' * 64, 'imageId': 'sha256:' + '2' * 64}
        path = self.root/'runtime-receipt.json'
        path.write_text(json.dumps(receipt))
        image = self.inspection()
        def docker(args, **kwargs):
            return json.dumps([image]).encode() if args[1] == 'inspect' else self.release['backendJarSha256'] + '  /app/app.jar\n'
        class RuntimeResponse(Response):
            headers = {'Cache-Control': 'no-store, max-age=0'}
        def fetch(url):
            self.assertEqual(url, 'https://demo.invalid/deployment.json')
            return RuntimeResponse((self.root/'web/deployment.json').read_bytes())
        with patch.object(gate.subprocess, 'check_output', side_effect=docker):
            result = gate.publish_status(self.root, path, self.root/'web', 'https://demo.invalid', fetch)
            self.assertEqual(result['status'], 'verified')
            self.assertEqual((self.root/'web/deployment.json').stat().st_mode & 0o777, 0o644)
            RuntimeResponse.headers = {}
            with self.assertRaisesRegex(gate.GateError, '不能缓存'):
                gate.publish_status(self.root, path, self.root/'web', 'https://demo.invalid', fetch)

    def test_duplicate_json_and_non_https_origins_fail_closed(self):
        with self.assertRaises(gate.GateError):
            gate.json_bytes('{"backendCommit":"a","backendCommit":"b"}')
        for origin in ['http://demo.invalid', 'https://user:secret@demo.invalid',
                       'https://demo.invalid/path', 'https://demo.invalid?secret=1']:
            with self.assertRaises(gate.GateError):
                gate.public_origin(origin)


if __name__ == '__main__':
    unittest.main()
