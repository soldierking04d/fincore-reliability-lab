#!/usr/bin/env bash
# 发布后验收：/health 不覆盖 Kafka，必须真实跑一次 Outbox → Kafka → Worker 交割。
# 公网全局限流为每分钟 2 次；失败时不要循环重试，先查 Topic 和 Outbox。
set -euo pipefail

base_url="${1:-https://124.223.164.254}"
python="${FINCORE_PYTHON:-python3}"
body="$(mktemp)"
trap 'rm -f "$body"' EXIT

status="$(curl -sS -m 45 -X POST -o "$body" -w '%{http_code}' "$base_url/lab/scenarios/trading-lifecycle")"
if [[ "$status" != 200 ]] || ! "$python" -c 'import json,sys; result=json.load(open(sys.argv[1],encoding="utf-8")); sys.exit(0 if isinstance(result,dict) and result.get("finalStatus")=="PASS" else 1)' "$body"; then
  echo "资金全链路验收失败：HTTP $status" >&2
  head -c 400 "$body" >&2
  echo >&2
  exit 1
fi
echo "资金全链路验收通过"
