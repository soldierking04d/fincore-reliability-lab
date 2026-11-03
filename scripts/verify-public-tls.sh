#!/usr/bin/env bash
# 证书是短期 IP 证书，续期曾经失败过；剩余有效期不足时提前失败。
set -euo pipefail

host="${1:-124.223.164.254}"
min_seconds="${2:-172800}"
# 仅检查到期时间不足以验证身份和证书链；先使用系统信任库验证HTTPS握手。
curl --silent --show-error --head --output /dev/null --max-time 20 --proto '=https' "https://$host/"
certificate="$(openssl s_client -connect "$host:443" -servername "$host" </dev/null 2>/dev/null | openssl x509)"
if ! openssl x509 -noout -checkend "$min_seconds" <<<"$certificate" >/dev/null; then
  echo "TLS 证书剩余有效期不足 $min_seconds 秒" >&2
  exit 1
fi
echo "TLS 证书有效期核对通过：$(openssl x509 -noout -enddate <<<"$certificate")"
