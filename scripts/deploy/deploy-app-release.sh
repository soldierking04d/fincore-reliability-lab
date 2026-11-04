#!/usr/bin/env bash
set -Eeuo pipefail
umask 077
script_dir="$(cd "$(dirname "$0")" && pwd)"
source "$script_dir/schema-compatibility.sh"

# CI 原始发行包与公开 GitHub 证据必须先核验，不接受手改版本声明或跳过门禁。
release_dir="${1:?用法：deploy-app-release.sh /绝对路径/发行目录}"
project_dir="${FINCORE_PROJECT_DIR:-/opt/fincore-reliability-lab}"
gate="$project_dir/scripts/deploy/verify-release.py"
web_root="$project_dir/infra/nginx/html"
[[ "$release_dir" == /* && -d "$release_dir" && "$project_dir" == /opt/fincore-reliability-lab ]] || exit 2
[[ "$(id -u)" == 0 ]] || { echo "请通过 sudo 执行项目级发布。" >&2; exit 2; }
for command in docker jq flock python3 sha256sum curl tar; do command -v "$command" >/dev/null; done
[[ -f "$gate" && ! -L "$gate" && -d "$web_root" && ! -L "$web_root" ]]
preflight_receipt="$(python3 "$gate" preflight "$release_dir")"
cd "$release_dir"
jq -e '.tests.failed == 0 and .tests.errors == 0 and .tests.skipped == 0 and .tests.total >= 113
  and .runtimeEvidence.httpLoad == true and .runtimeEvidence.brokerRecovery == true
  and .runtimeEvidence.databaseRestore == true and .runtimeEvidence.kafkaVolumeMigration == true
  and (.backendCommit | test("^[0-9a-f]{40}$")) and .backendCommit == .frontendCommit
  and (.databaseVersion | tostring) == "10"' release.json >/dev/null
release_id="$(jq -r .releaseId release.json)"
[[ "$release_id" =~ ^[a-zA-Z0-9-]+$ ]] || exit 2
source_commit="$(jq -r .backendCommit release.json)"
jar_sha="$(jq -r .backendJarSha256 release.json)"
backup_dir="/opt/fincore-backups/$release_id"
[[ ! -e "$backup_dir" ]] || { echo "发行编号已有备份，禁止覆盖或重用。" >&2; exit 2; }
exec 9>"$project_dir/.fincore-release.lock"
flock -n 9 || { echo "已有 FinCore 发布进行中。" >&2; exit 2; }

# 以实际容器的全部 Compose 来源为准，保留旧发行镜像、运行覆盖和持久卷锁。
app_id="$(docker ps -q --no-trunc --filter label=com.docker.compose.project=fincore-reliability-lab --filter label=com.docker.compose.service=app)"
[[ "$app_id" =~ ^[0-9a-f]{64}$ ]] || exit 2
config_files="$(docker inspect "$app_id" --format '{{index .Config.Labels "com.docker.compose.project.config_files"}}')"
IFS=',' read -r -a sources <<< "$config_files"
[[ ${#sources[@]} -gt 0 ]]
compose=(docker compose --project-name fincore-reliability-lab --project-directory "$project_dir")
for file in "${sources[@]}"; do
  [[ "$file" == /* && -f "$file" && ! -L "$file" ]] || { echo "Compose 来源缺失或不安全：$file" >&2; exit 2; }
  compose+=(-f "$file")
done
service_id() { "${compose[@]}" ps -q "$1"; }
[[ "$(service_id app)" == "$app_id" ]]
postgres_id="$(service_id postgres)"; nginx_id="$(service_id nginx)"; kafka_id="$(service_id kafka)"
for id in "$postgres_id" "$nginx_id" "$kafka_id"; do [[ "$id" =~ ^[0-9a-f]{64}$ ]]; done
curl -fsS --max-time 15 http://127.0.0.1/health | jq -e '.status == "UP"' >/dev/null
topics="$(docker exec "$kafka_id" /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:9092 --list)"
for topic in settlement.commands.v1 settlement.events.v1 matching.events.v1 spot.delivery.commands.v1; do
  awk -v topic="$topic" '$0==topic {found=1} END {exit !found}' <<< "$topics"
done
old_image="$(docker inspect "$app_id" --format '{{.Image}}')"
configured_image="$("${compose[@]}" config --format json | jq -er .services.app.image)"
[[ "$(docker image inspect "$configured_image" --format '{{.Id}}')" == "$old_image" ]]
new_tag="fincore-verified:$release_id"
if docker image inspect "$new_tag" >/dev/null 2>&1; then echo "目标镜像标签已存在，须核查后使用新发行编号。" >&2; exit 2; fi
pin_file="$project_dir/docker-compose.reviewed-volume-lock.json"
[[ -e "$pin_file" ]] || pin_file="$project_dir/docker-compose.release-pin.json"
pin_existed=false
if [[ -e "$pin_file" ]]; then
  [[ -f "$pin_file" && ! -L "$pin_file" ]]
  found=false
  for file in "${sources[@]}"; do [[ "$file" != "$pin_file" ]] || found=true; done
  [[ "$found" == true ]] || { echo "现有镜像锁未在实际 Compose 来源中，须先核查。" >&2; exit 2; }
  pin_existed=true
fi
deploy_compose=("${compose[@]}")
[[ "$pin_existed" == true ]] || deploy_compose+=(-f "$pin_file")
app_name="$(docker inspect "$app_id" --format '{{.Name}}')"
other_containers() {
  docker ps -aq --no-trunc | while read -r container; do
    docker inspect "$container" --format '{{.Name}} {{.Id}} {{.State.StartedAt}} {{.State.Status}} {{.Image}}' || return 1
  done | awk -v app="$app_name" '$1 != app' | sort
}
wait_app() {
  local attempt id address
  for attempt in {1..60}; do
    id="$("${deploy_compose[@]}" ps -q app)" || return 1
    address=""
    if [[ -n "$id" ]]; then
      address="$(docker inspect "$id" --format '{{json .NetworkSettings.Networks}}' | jq -r '[.[]|.IPAddress|select(length>0)]|.[0] // ""')" || return 1
    fi
    if [[ "$address" =~ ^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$ ]] &&
        curl -fsS --max-time 3 "http://$address:8080/actuator/health" 2>/dev/null | jq -e '.status=="UP"' >/dev/null; then return 0; fi
    sleep 3
  done
  return 1
}
reload_nginx() { docker exec "$nginx_id" nginx -t && docker exec "$nginx_id" nginx -s reload; }
assert_unchanged() {
  other_containers > "$backup_dir/other-containers.after" || return 1
  cmp "$backup_dir/other-containers.before" "$backup_dir/other-containers.after" || return 1
  (cd "$project_dir" && sha256sum --check --strict "$backup_dir/env.sha256" >/dev/null) || return 1
}
web_files() {
  # 按 CI 清单逐个保存、原子替换或恢复；历史哈希资源保留，本次新增文件可删除回退。
  python3 - "$1" "$release_dir" "$web_root" "$backup_dir" <<'PY'
import json, os, pathlib, shutil, stat, sys, tempfile
action, release, web, backup = sys.argv[1:]
release, web, backup = map(pathlib.Path, (release, web, backup))
if action in ('backup', 'install'):
    assets = json.loads((release/'release.json').read_text())['webAssets']
    if not isinstance(assets, dict) or 'index.html' not in assets or {'release.json', 'deployment.json'} & assets.keys():
        raise SystemExit('发行网页清单无效')
    names = sorted(name for name in assets if name != 'index.html') + ['index.html', 'release.json']
def target_for(name):
    path = pathlib.PurePosixPath(name)
    if path.is_absolute() or '..' in path.parts or str(path) != name:
        raise SystemExit('网页路径不安全：'+name)
    target = web/name
    if any(parent.is_symlink() for parent in (target, *target.parents) if parent == web or web in parent.parents):
        raise SystemExit('网页目标含符号链接：'+name)
    if target.exists() and not target.is_file(): raise SystemExit('网页目标不是普通文件：'+name)
    return target
def replace(source, target, mode):
    # 发布进程的 umask 为 077；仅将本次新建的每层公开目录显式设为可读。
    missing = []
    directory = target.parent
    while directory != web and not directory.exists():
        missing.append(directory)
        directory = directory.parent
    for directory in reversed(missing):
        directory.mkdir(mode=0o755)
        directory.chmod(0o755)
    descriptor, name = tempfile.mkstemp(prefix='.fincore-release-', dir=target.parent)
    try:
        with os.fdopen(descriptor, 'wb') as writer, source.open('rb') as reader:
            shutil.copyfileobj(reader, writer)
        os.chmod(name, mode)
        os.replace(name, target)
    finally:
        if os.path.exists(name): os.unlink(name)
if action == 'backup':
    journal = {}
    for name in names + ['deployment.json']:
        target = target_for(name)
        journal[name] = target.exists()
        if target.exists():
            saved = backup/'web'/name
            saved.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(target, saved)
    (backup/'web-restore.json').write_text(json.dumps(journal))
elif action == 'publishing':
    # 运行凭据由部署时生成，不把候选 commit 或 CI 构建时间冒充已上线事实。
    source = backup/'publishing.json'
    source.write_text(json.dumps({'schemaVersion': 1, 'status': 'publishing'}) + '\n')
    replace(source, target_for('deployment.json'), 0o644)
elif action == 'install':
    for name in names:
        source = release/'release.json' if name == 'release.json' else release/'web'/name
        replace(source, target_for(name), 0o644)
elif action in ('rollback', 'rollback-content'):
    for name, existed in json.loads((backup/'web-restore.json').read_text()).items():
        if action == 'rollback-content' and name == 'deployment.json': continue
        target = target_for(name)
        if existed:
            saved = backup/'web'/name
            replace(saved, target, stat.S_IMODE(saved.stat().st_mode))
        elif target.exists(): target.unlink()
else:
    raise SystemExit('未知网页操作')
PY
}

# 所有回执和运行时材料均在发行包外；CI 原始 ZIP 与输入文件始终不改。
mkdir -m 0700 "$backup_dir"
printf '%s\n' "$preflight_receipt" > "$backup_dir/preflight.json"
other_containers > "$backup_dir/other-containers.before"
(cd "$project_dir" && sha256sum .env) > "$backup_dir/env.sha256"
docker exec "$postgres_id" pg_dump -U fincore -d fincore -Fc > "$backup_dir/fincore-before.dump"
[[ -s "$backup_dir/fincore-before.dump" ]]
tar -C "$web_root" -czf "$backup_dir/web-before.tar.gz" .
web_files backup
[[ ! -f "$web_root/release.json" ]] || cp -p "$web_root/release.json" "$backup_dir/release.json"
if [[ "$pin_existed" == true ]]; then cp -p "$pin_file" "$backup_dir/pin.json"; else printf '{}\n' > "$backup_dir/pin.json"; fi
mutated=false
rollback() {
  local ok=true app_restored=true current_schema previous_schema
  # publish-status 可能已写入新凭据后才在 HTTPS 核对失败；回退换应用前先撤下绿色状态。
  web_files publishing || ok=false
  # V8 资金迁移生效后，只允许已审查的兼容应用继续处理；从不自动恢复数据库。
  current_schema="$(docker exec "$postgres_id" psql -X -U fincore -d fincore -Atc "SELECT count(*) FROM flyway_schema_history WHERE version='8' AND success")" || return 1
  previous_schema="$(jq -r '.databaseVersion // "unknown"' "$backup_dir/release.json" 2>/dev/null || echo unknown)"
  if [[ "$current_schema" != 0 ]] && ! fincore_schema_compatible "$previous_schema"; then
    printf '%s\n' FAILED_REQUIRES_V8_COMPATIBLE_APP > "$backup_dir/release-status.txt"
    "${deploy_compose[@]}" stop app || return 1
    echo "旧应用资金模型不兼容，已停止接单；保留账务和备份，等待兼容修复。" >&2
    return 1
  fi
  if [[ "$pin_existed" == true ]]; then
    [[ ! -L "$pin_file" ]] || return 1
    cat "$backup_dir/pin.json" > "$pin_file" || return 1
    chmod --reference="$backup_dir/pin.json" "$pin_file" || return 1
  else
    rm -f -- "$pin_file" || return 1
  fi
  deploy_compose=("${compose[@]}")
  "${deploy_compose[@]}" up -d --no-deps --no-build --pull never app || { ok=false; app_restored=false; }
  wait_app || { ok=false; app_restored=false; }
  reload_nginx || { ok=false; app_restored=false; }
  [[ "$(docker inspect "$(service_id app)" --format '{{.Image}}')" == "$old_image" ]] || { ok=false; app_restored=false; }
  if [[ "$app_restored" == true ]]; then
    web_files rollback || ok=false
  else
    # 旧应用未恢复时继续显示未核验，不能恢复旧绿色状态误导访客。
    web_files rollback-content || ok=false
    web_files publishing || ok=false
  fi
  curl -fsS --max-time 15 http://127.0.0.1/health | jq -e '.status=="UP"' >/dev/null || ok=false
  assert_unchanged || ok=false
  [[ "$ok" == true ]] || return 1
  printf '%s\n' ROLLED_BACK_CHECK_HEALTH > "$backup_dir/release-status.txt"
}
on_failure() {
  local code="$1"
  trap - ERR INT TERM
  set +e
  if [[ "$mutated" == true ]]; then
    rollback || printf '%s\n' FAILED_ROLLBACK_REQUIRES_REVIEW > "$backup_dir/release-status.txt"
  else
    printf '%s\n' FAILED_BEFORE_MUTATION > "$backup_dir/release-status.txt"
  fi
  echo "发布失败；未恢复数据库。请检查备份及状态：$backup_dir" >&2
  exit "$code"
}
trap 'on_failure "$?"' ERR
trap 'on_failure 130' INT
trap 'on_failure 143' TERM
docker build --network=none --pull=false --build-arg "FINCORE_RUNTIME_BASE=$old_image" \
  --build-arg "FINCORE_SOURCE_COMMIT=$source_commit" --build-arg "FINCORE_JAR_SHA256=$jar_sha" \
  -f Dockerfile.release -t "$new_tag" .
new_image="$(docker image inspect "$new_tag" --format '{{.Id}}')"
[[ "$new_image" =~ ^sha256:[0-9a-f]{64}$ ]]
jq --arg image "$new_image" '.services.app.image=$image' "$backup_dir/pin.json" > "$backup_dir/new-pin.json"
# 只修改 image 字段，其余卷、运行参数及文件 inode 均保留。
if [[ "$pin_existed" == true ]]; then
  cmp <(jq -Sc 'del(.services.app.image)' "$backup_dir/pin.json") <(jq -Sc 'del(.services.app.image)' "$backup_dir/new-pin.json")
fi
mutated=true
web_files publishing
cat "$backup_dir/new-pin.json" > "$pin_file"
[[ "$pin_existed" != true ]] || chmod --reference="$backup_dir/pin.json" "$pin_file"
[[ "$("${deploy_compose[@]}" config --format json | jq -er .services.app.image)" == "$new_image" ]]
"${deploy_compose[@]}" up -d --no-deps --no-build --pull never app
wait_app
new_app_id="$("${deploy_compose[@]}" ps -q app)"
[[ "$new_app_id" =~ ^[0-9a-f]{64}$ && "$(docker inspect "$new_app_id" --format '{{.Image}}')" == "$new_image" ]]
[[ "$(docker exec "$new_app_id" sha256sum /app/app.jar | awk '{print $1}')" == "$jar_sha" ]]
docker inspect "$new_app_id" --format '{{json .Config.Labels}}' |
  jq -e --arg commit "$source_commit" --arg sha "$jar_sha" '.["org.opencontainers.image.revision"]==$commit and .["io.fincore.jar.sha256"]==$sha' >/dev/null
reload_nginx
curl -fsS --max-time 15 http://127.0.0.1/health | jq -e '.status=="UP"' >/dev/null
actual_schema="$(docker exec "$postgres_id" psql -X -U fincore -d fincore -Atc "SELECT max(version::integer) FROM flyway_schema_history WHERE success AND version ~ '^[0-9]+$'")"
[[ "$actual_schema" == "$(jq -r '.databaseVersion | tostring' release.json)" ]]
web_files install
python3 "$gate" postflight "$release_dir" --app-id "$new_app_id" --web-root "$web_root" --base-url https://124.223.164.254 > "$backup_dir/postflight.json"
assert_unchanged
python3 "$gate" publish-status "$release_dir" --receipt "$backup_dir/postflight.json" --web-root "$web_root" --base-url https://124.223.164.254 > "$backup_dir/publish-status.json"
printf '%s\n' DEPLOYED > "$backup_dir/release-status.txt"
trap - ERR INT TERM
echo "FinCore 已通过版本门禁并发布：$release_id；备份及核验回执：$backup_dir"
