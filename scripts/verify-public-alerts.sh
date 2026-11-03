#!/usr/bin/env bash
# 读取公网固定查询；取不到数据与存在告警都算失败，不把缺数当作健康。
set -euo pipefail

base_url="${1:-https://124.223.164.254}"
python="${FINCORE_PYTHON:-python3}"
alert_query='(count(ALERTS{alertname=~"FinCore.*",alertstate="firing"}) or vector(0)) and on() (count(fincore_alert_rules_loaded{rule_group=~"availability|delivery"}) == 2) and on() (min(fincore_alert_rules_loaded{rule_group=~"availability|delivery"}) == 1) and on() (min(timestamp(fincore_alert_rules_loaded{rule_group=~"availability|delivery"})) > time() - 45)'
query="($alert_query) and on() (max(up{job=\"fincore\"}) == 1) and on() (max(timestamp(up{job=\"fincore\"})) > time() - 45)"
encoded="$("$python" -c 'import sys,urllib.parse; print(urllib.parse.quote(sys.argv[1],safe="~!*\x27()"),end="")' "$query")"
body="$(curl -fsS -m 20 "$base_url/prometheus/api/v1/query?query=$encoded")"
firing="$("$python" -c '
import json,math,sys,time
payload=json.loads(sys.argv[1])
if payload.get("status")!="success" or payload.get("data",{}).get("resultType")!="vector": raise ValueError("告警查询失败")
data=payload["data"]["result"]
if not isinstance(data,list) or len(data)!=1: raise ValueError("未取得唯一告警样本")
timestamp,raw=data[0]["value"]
value=float(raw); age=time.time()-float(timestamp)
if not math.isfinite(value) or value<0 or not value.is_integer() or not math.isfinite(age) or age>60 or age< -30: raise ValueError("告警样本缺失或过期")
print(int(value),end="")' "$body")"
if [[ "$firing" != 0 ]]; then
  echo "线上有 $firing 条告警正在触发" >&2
  exit 1
fi
echo "线上告警核对通过：0 条触发"
