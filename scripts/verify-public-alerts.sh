#!/usr/bin/env bash
# 读取公网固定查询；取不到数据与存在告警都算失败，不把缺数当作健康。
set -euo pipefail

base_url="${1:-https://124.223.164.254}"
alert_query='(count(ALERTS{alertname=~"FinCore.*",alertstate="firing"}) or vector(0)) and on() (count(fincore_alert_rules_loaded{rule_group=~"availability|delivery"}) == 2) and on() (min(fincore_alert_rules_loaded{rule_group=~"availability|delivery"}) == 1) and on() (min(timestamp(fincore_alert_rules_loaded{rule_group=~"availability|delivery"})) > time() - 45)'
query="($alert_query) and on() (max(up{job=\"fincore\"}) == 1) and on() (max(timestamp(up{job=\"fincore\"})) > time() - 45)"
encoded="$(node -e 'process.stdout.write(encodeURIComponent(process.argv[1]))' "$query")"
body="$(curl -fsS -m 20 "$base_url/prometheus/api/v1/query?query=$encoded")"
firing="$(node -e '
const payload = JSON.parse(process.argv[1]);
if (payload.status !== "success" || payload.data?.resultType !== "vector") throw new Error("告警查询失败");
const data = payload.data.result;
if (data.length !== 1) throw new Error("未取得唯一告警样本");
const [timestamp, raw] = data[0].value;
const value = Number(raw), age = Date.now() / 1000 - timestamp;
if (!Number.isFinite(value) || value < 0 || !Number.isInteger(value) || !Number.isFinite(age) || age > 60 || age < -30) throw new Error("告警样本缺失或过期");
process.stdout.write(String(value));' "$body")"
if [[ "$firing" != 0 ]]; then
  echo "线上有 $firing 条告警正在触发" >&2
  exit 1
fi
echo "线上告警核对通过：0 条触发"
