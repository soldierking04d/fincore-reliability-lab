#!/usr/bin/env python3
"""发布门禁：把 GitHub 成功 CI、完整制品和实际运行字节连在一起。只读验收不发业务请求。"""
import argparse
import concurrent.futures
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import stat
import subprocess
import sys
import tempfile
import urllib.error
import urllib.parse
import urllib.request
import zipfile
from datetime import datetime, timezone

REPOSITORY = 'soldierking04d/fincore-reliability-lab'
WORKFLOW = '.github/workflows/ci.yml'
ARTIFACT_NAME = 'fincore-release-bundle'
EXTERNAL_FILES = {'ci-artifact.zip', 'ci-artifact.json'}
SHA = re.compile(r'^[0-9a-f]{64}$')
COMMIT = re.compile(r'^[0-9a-f]{40}$')
MAX_BYTES = 1024 * 1024 * 1024


class GateError(Exception):
    pass


def require(condition, message):
    if not condition:
        raise GateError(message)


def unique_object(pairs):
    result = {}
    for key, value in pairs:
        require(key not in result, 'JSON 重复字段：' + key)
        result[key] = value
    return result


def json_bytes(data):
    return json.loads(data, object_pairs_hook=unique_object)


def digest_stream(stream):
    total, digest = 0, hashlib.sha256()
    for chunk in iter(lambda: stream.read(1024 * 1024), b''):
        total += len(chunk)
        require(total <= MAX_BYTES, '文件超过发布门禁大小上限')
        digest.update(chunk)
    return digest.hexdigest()


def file_digest(path):
    with Path(path).open('rb') as stream:
        return digest_stream(stream)


def safe_name(name):
    require(isinstance(name, str) and name and '\\' not in name and '\x00' not in name,
            '非法制品路径')
    path = PurePosixPath(name)
    require(not path.is_absolute() and '..' not in path.parts and str(path) == name,
            '制品路径越界或未规范化：' + name)
    require(not any(ord(c) < 32 for c in name), '制品路径包含控制字符')
    return name


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        raise GateError('验收请求发生重定向：' + req.full_url)


def open_url(url):
    # 固定 HTTPS、系统证书校验，不接受生产 skip/TLS 绕过开关。
    require(urllib.parse.urlsplit(url).scheme == 'https', '验收只接受 HTTPS')
    request = urllib.request.Request(url, headers={
        'User-Agent': 'FinCore-Release-Gate/1', 'Accept': 'application/vnd.github+json',
        'Cache-Control': 'no-cache'})
    return urllib.request.build_opener(NoRedirect()).open(request, timeout=30)


def github_api(endpoint):
    require(not endpoint.startswith('/') and '..' not in endpoint and '://' not in endpoint,
            '非法 GitHub API 路径')
    with open_url('https://api.github.com/repos/' + REPOSITORY + '/' + endpoint) as response:
        require(response.status == 200, 'GitHub API 未返回 200')
        return json_bytes(response.read(8 * 1024 * 1024))


def positive_int(value, field):
    require(type(value) is int and value > 0, '非法 ' + field)
    return value


def github_identity(release, receipt, api=github_api):
    commit = release.get('backendCommit')
    require(isinstance(commit, str) and COMMIT.fullmatch(commit), '后端提交号无效')
    require(release.get('frontendCommit') == commit, '前后端提交不一致；禁止降级为只发布页面')
    require(release.get('repository') == REPOSITORY, '发布仓库不匹配')
    provenance = release.get('provenance', {})
    require(provenance.get('sourceCommit') == commit and provenance.get('workflowPath') == WORKFLOW,
            'CI 来源与发布代码不匹配')
    run_id = positive_int(provenance.get('runId'), 'CI run ID')
    attempt = positive_int(provenance.get('runAttempt'), 'CI run attempt')
    artifact_id = positive_int(receipt.get('artifactId'), 'artifact ID')
    head = api('git/ref/heads/main')
    require(head.get('ref') == 'refs/heads/main' and head.get('object', {}).get('sha') == commit,
            '目标提交不是当前 GitHub main；重新准备最新完整发布包')
    run = api('actions/runs/' + str(run_id))
    require(run.get('id') == run_id and run.get('head_sha') == commit
            and run.get('head_branch') == 'main' and run.get('event') == 'push'
            and run.get('path') == WORKFLOW and run.get('run_attempt') == attempt
            and run.get('status') == 'completed' and run.get('conclusion') == 'success'
            and run.get('repository', {}).get('full_name') == REPOSITORY
            and run.get('head_repository', {}).get('full_name') == REPOSITORY,
            'GitHub 工作流、提交、分支、执行轮次或成功状态不匹配')
    artifact = api('actions/artifacts/' + str(artifact_id))
    require(artifact.get('id') == artifact_id and artifact.get('name') == ARTIFACT_NAME
            and artifact.get('expired') is False
            and artifact.get('workflow_run', {}).get('id') == run_id
            and artifact.get('workflow_run', {}).get('head_sha') == commit,
            'GitHub 制品不属于目标成功 CI')
    digest = artifact.get('digest', '')
    require(isinstance(digest, str) and digest.startswith('sha256:') and SHA.fullmatch(digest[7:]),
            'GitHub 制品缺少可信 SHA-256')
    # 同一个 run 重跑后，不能把前一轮残留制品冒充当前轮产物。
    require(datetime.fromisoformat(artifact['created_at'].replace('Z', '+00:00'))
            >= datetime.fromisoformat(run['run_started_at'].replace('Z', '+00:00')),
            '制品早于当前 CI 执行轮次')
    require(release.get('ciUrl') == 'https://github.com/' + REPOSITORY + '/actions/runs/' + str(run_id),
            'CI 链接不匹配')
    return {'commit': commit, 'ciRunId': run_id, 'ciRunAttempt': attempt,
            'artifactId': artifact_id, 'artifactZipSha256': digest[7:]}


def zip_inventory(archive):
    result, total = {}, 0
    for item in archive.infolist():
        if item.is_dir():
            safe_name(item.filename.rstrip('/'))
            continue
        name = safe_name(item.filename)
        require(name not in result and name not in EXTERNAL_FILES, 'ZIP 重复或保留文件：' + name)
        mode = stat.S_IFMT(item.external_attr >> 16)
        require(mode in (0, stat.S_IFREG), 'ZIP 不能包含符号链接或特殊文件')
        total += item.file_size
        require(len(result) < 10000 and total <= MAX_BYTES, '发布 ZIP 大小或文件数超限')
        result[name] = item
    return result


def validate_bundle(release_dir, api=github_api):
    root = Path(release_dir).absolute()
    require(root.is_dir() and not root.is_symlink(), '发布目录不存在或是符号链接')
    for parent in root.parents:
        require(not parent.is_symlink(), '发布目录经过符号链接')
    release = json_bytes((root / 'release.json').read_bytes())
    receipt = json_bytes((root / 'ci-artifact.json').read_bytes())
    identity = github_identity(release, receipt, api)
    require(file_digest(root / 'ci-artifact.zip') == identity['artifactZipSha256'],
            '原始发布 ZIP 与 GitHub 摘要不一致')
    with zipfile.ZipFile(root / 'ci-artifact.zip') as archive:
        items = zip_inventory(archive)
        required = {'app.jar', 'release.json', 'Dockerfile.release', '.dockerignore',
                    'SHA256SUMS', 'web/index.html'}
        require(required <= set(items), '完整前后端发布包缺少必需文件')
        actual = set()
        for path in root.rglob('*'):
            require(not path.is_symlink() and (path.is_file() or path.is_dir()),
                    '发布目录包含符号链接或特殊文件')
            if path.is_file():
                actual.add(str(path.relative_to(root)))
        require(actual == set(items) | EXTERNAL_FILES, '发布目录混入未受 CI 约束的文件或漏文件')
        hashes = {}
        for name, item in items.items():
            with archive.open(item) as stream:
                hashes[name] = digest_stream(stream)
            require(file_digest(root / name) == hashes[name], '解压输入被修改：' + name)
        records = {}
        for line in (root / 'SHA256SUMS').read_text().splitlines():
            match = re.fullmatch(r'([0-9a-f]{64}) [ *](.+)', line)
            require(match is not None, '发布清单格式错误')
            name = safe_name(match[2])
            require(name not in records, '发布清单重复项')
            records[name] = match[1]
        require(set(records) == set(items) - {'SHA256SUMS'}, '清单未覆盖全部 CI 输入')
        require(all(hashes[name] == digest for name, digest in records.items()), '发布清单摘要错误')
    jar = release.get('backendJarSha256')
    require(isinstance(jar, str) and SHA.fullmatch(jar) and jar == release.get('applicationSha256')
            and jar == hashes['app.jar'], 'JAR 与发布代码证据不匹配')
    assets = release.get('webAssets')
    require(isinstance(assets, dict) and assets and 'index.html' in assets, '缺少网页资源清单')
    require(set('web/' + safe_name(name) for name in assets)
            == {name for name in items if name.startswith('web/')}, '网页清单遗漏资源或包含额外文件')
    require(not {'release.json', 'SHA256SUMS', 'deployment.json'} & set(assets),
            '网页清单不能覆盖发布元数据或运行核验凭据')
    for name, digest in assets.items():
        require(isinstance(digest, str) and SHA.fullmatch(digest) and hashes['web/' + name] == digest,
                '网页资源摘要错误：' + name)
    require(release.get('webIndexSha256') == assets['index.html'], '首页摘要不匹配')
    identity.update({'jarSha256': jar, 'webFiles': len(assets), 'status': 'verified'})
    return release, identity


def validate_runtime(release, app_id, inspect, jar_sha):
    require(re.fullmatch('[0-9a-f]{64}', app_id) is not None, '非法应用容器 ID')
    require(inspect.get('Id') == app_id and inspect.get('State', {}).get('Running') is True,
            '应用容器不是预期运行实例')
    labels = inspect.get('Config', {}).get('Labels') or {}
    require(labels.get('com.docker.compose.project') == 'fincore-reliability-lab'
            and labels.get('com.docker.compose.service') == 'app', '容器不属于本项目 app 服务')
    require(labels.get('org.opencontainers.image.revision') == release['backendCommit'],
            '运行镜像提交号不匹配（可能继承了旧镜像标签）')
    require(labels.get('io.fincore.jar.sha256') == release['backendJarSha256'] == jar_sha,
            '运行中 JAR、镜像标签与 CI 制品不一致')
    require(re.fullmatch('sha256:[0-9a-f]{64}', inspect.get('Image', '')) is not None,
            '无法确认不可变运行镜像 ID')


def public_origin(value):
    parts = urllib.parse.urlsplit(value)
    require(parts.scheme == 'https' and parts.hostname and not parts.username and not parts.password
            and parts.path in ('', '/') and not parts.query and not parts.fragment,
            '公网验收地址必须是无凭据的 HTTPS 源地址')
    return value.rstrip('/')


def validate_online_files(release, release_dir, web_root, base_url, fetch=open_url):
    root = Path(web_root)
    origin = public_origin(base_url)
    assets = dict(release['webAssets'])
    assets['release.json'] = file_digest(Path(release_dir) / 'release.json')

    def check(entry):
        name, expected = entry
        target = root / name
        require(not any(p.is_symlink() for p in [target] + list(target.parents)),
                '线上网页资源经过符号链接：' + name)
        require(file_digest(target) == expected, '线上文件与 CI 不一致：' + name)
        suffix = '' if name == 'index.html' else urllib.parse.quote(name, safe='/')
        with fetch(origin + '/' + suffix) as response:
            require(response.status == 200, '公网资源不是 HTTP 200：' + name)
            require(digest_stream(response) == expected, '公网响应与 CI 不一致：' + name)
        return name

    # 仅并发 GET，既验证文件系统，也验证代理实际返回的每个资源，包含 JS/CSS/手册。
    with concurrent.futures.ThreadPoolExecutor(max_workers=4) as pool:
        return len(list(pool.map(check, assets.items())))


def postflight(root, app_id, web_root, base_url, api=github_api):
    release, identity = validate_bundle(root, api)
    inspect = json_bytes(subprocess.check_output(['docker', 'inspect', app_id]))[0]
    jar = subprocess.check_output(['docker', 'exec', app_id, 'sha256sum', '/app/app.jar'], text=True).split()[0]
    validate_runtime(release, app_id, inspect, jar)
    identity.update({'imageId': inspect['Image'], 'appContainerId': app_id,
                     'httpsFilesMatched': validate_online_files(release, root, web_root, base_url)})
    # 收尾时再读 main，不能把发布期间已经落后的目标报告为最新版本。
    require(api('git/ref/heads/main').get('object', {}).get('sha') == release['backendCommit'],
            '发布期间 GitHub main 已更新；本次不能标记为最新完整发布')
    identity['verifiedAt'] = datetime.now(timezone.utc).isoformat()
    identity['releaseSha256'] = file_digest(Path(root) / 'release.json')
    return identity



def deployment_snapshot(release, receipt, now=None):
    """发布时间来自真正完成上线核验的服务器时刻，不借用 CI 构建时间。"""
    now = now or datetime.now(timezone.utc)
    require(receipt.get('status') == 'verified', '只能发布已核验的运行凭据')
    provenance = release['provenance']
    require(receipt.get('commit') == release['backendCommit'] == release['frontendCommit']
            and receipt.get('jarSha256') == release['backendJarSha256'] == release['applicationSha256']
            and receipt.get('ciRunId') == provenance['runId']
            and receipt.get('ciRunAttempt') == provenance['runAttempt']
            and receipt.get('httpsFilesMatched') == len(release['webAssets']) + 1,
            '运行凭据与当前前后端、JAR 或 CI 不一致')
    verified = datetime.fromisoformat(receipt['verifiedAt'].replace('Z', '+00:00'))
    require(verified.tzinfo is not None and 0 <= (now - verified).total_seconds() <= 120,
            '上线凭据过期或时间无效，必须重新核验')
    run_id, attempt = provenance['runId'], provenance['runAttempt']
    return {'schemaVersion': 1, 'status': 'verified', 'releaseId': release['releaseId'],
            'frontendCommit': release['frontendCommit'], 'backendCommit': release['backendCommit'],
            'jarSha256': release['backendJarSha256'], 'publishedAt': now.isoformat(),
            'verifiedAt': verified.isoformat(),
            'ci': {'status': 'success', 'runId': run_id, 'attempt': attempt,
                   'url': 'https://github.com/' + REPOSITORY + '/actions/runs/' + str(run_id)
                   + '/attempts/' + str(attempt)}}


def publish_status(root, receipt_path, web_root, base_url, fetch=open_url):
    release = json_bytes((Path(root) / 'release.json').read_bytes())
    receipt = json_bytes(Path(receipt_path).read_bytes())
    require(receipt.get('releaseSha256') == file_digest(Path(root) / 'release.json'),
            '核验后的发行声明被修改')
    body = deployment_snapshot(release, receipt)
    app_id = receipt['appContainerId']
    inspect = json_bytes(subprocess.check_output(['docker', 'inspect', app_id]))[0]
    jar = subprocess.check_output(['docker', 'exec', app_id, 'sha256sum', '/app/app.jar'], text=True).split()[0]
    validate_runtime(release, app_id, inspect, jar)
    require(inspect['Image'] == receipt['imageId'], '核验后运行镜像已变化')
    target = Path(web_root) / 'deployment.json'
    require(target.parent.is_dir() and not any(p.is_symlink() for p in [target] + list(target.parents)),
            '运行凭据目标路径不安全')
    data = (json.dumps(body, ensure_ascii=False, indent=2) + '\n').encode()
    descriptor, temporary = tempfile.mkstemp(prefix='.fincore-deployment-', dir=target.parent)
    try:
        with os.fdopen(descriptor, 'wb') as writer:
            writer.write(data)
        os.chmod(temporary, 0o644)
        os.replace(temporary, target)
    finally:
        if os.path.exists(temporary):
            os.unlink(temporary)
    with fetch(public_origin(base_url) + '/deployment.json') as response:
        require(response.status == 200 and response.read() == data,
                '公开运行凭据与服务器核验结果不一致')
        require('no-store' in response.headers.get('Cache-Control', ''), '运行凭据不能缓存')
    return body


def prepare(run_id, output, api=github_api):
    root = Path(output).absolute()
    require(not root.exists() and not root.is_symlink(), '准备目录已存在，禁止覆盖旧发行')
    run = api('actions/runs/' + str(run_id))
    listing = api('actions/runs/' + str(run_id) + '/artifacts?per_page=100')
    candidates = [a for a in listing['artifacts'] if a['name'] == ARTIFACT_NAME and not a['expired']
                  and a['created_at'] >= run['run_started_at']]
    require(len(candidates) == 1, '成功 CI 的当前执行轮次未找到唯一完整前后端制品')
    artifact = candidates[0]
    # 创建输出前先验证 main/CI 身份，制品中的正式证据稍后还要逐字节校验。
    release = {'backendCommit': run['head_sha'], 'frontendCommit': run['head_sha'],
               'repository': REPOSITORY, 'ciUrl': run['html_url'],
               'provenance': {'sourceCommit': run['head_sha'], 'workflowPath': WORKFLOW,
                              'runId': run_id, 'runAttempt': run['run_attempt']}}
    receipt = {'artifactId': artifact['id']}
    identity = github_identity(release, receipt, api)
    root.mkdir(mode=0o700, parents=True)
    archive_path = root / 'ci-artifact.zip'
    # gh 使用本机已登录凭据下载，不将凭据复制给服务器，也不写入制品。
    with archive_path.open('xb') as writer:
        subprocess.run([os.environ.get('GH_BIN', 'gh'), 'api',
                        'repos/' + REPOSITORY + '/actions/artifacts/' + str(artifact['id']) + '/zip'],
                       stdout=writer, check=True)
    require(file_digest(archive_path) == identity['artifactZipSha256'], '下载的 ZIP 与 GitHub 摘要不符')
    with zipfile.ZipFile(archive_path) as archive:
        for name, item in zip_inventory(archive).items():
            target = root / name
            target.parent.mkdir(parents=True, exist_ok=True)
            with archive.open(item) as reader, target.open('xb') as writer:
                shutil.copyfileobj(reader, writer)
    (root / 'ci-artifact.json').write_text(json.dumps(receipt) + '\n')
    return validate_bundle(root, api)[1]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest='command', required=True)
    prep = commands.add_parser('prepare')
    prep.add_argument('--run', type=int, required=True)
    prep.add_argument('--output', required=True)
    for mode in ('preflight', 'postflight', 'publish-status'):
        command = commands.add_parser(mode)
        command.add_argument('release_dir')
        if mode == 'postflight':
            command.add_argument('--app-id', required=True)
        if mode == 'publish-status':
            command.add_argument('--receipt', required=True)
        if mode in ('postflight', 'publish-status'):
            command.add_argument('--web-root', required=True)
            command.add_argument('--base-url', default='https://124.223.164.254')
    args = parser.parse_args()
    if args.command == 'prepare':
        result = prepare(args.run, args.output)
    elif args.command == 'preflight':
        result = validate_bundle(args.release_dir)[1]
    elif args.command == 'postflight':
        result = postflight(args.release_dir, args.app_id, args.web_root, args.base_url)
    else:
        result = publish_status(args.release_dir, args.receipt, args.web_root, args.base_url)
    print(json.dumps(result, ensure_ascii=False))


if __name__ == '__main__':
    try:
        main()
    except (GateError, OSError, ValueError, KeyError, TypeError, zipfile.BadZipFile,
            subprocess.SubprocessError) as error:
        print('发布一致性检查失败：' + str(error), file=sys.stderr)
        sys.exit(1)
