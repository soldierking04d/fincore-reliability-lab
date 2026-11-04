#!/usr/bin/env bash
# 已审查的资金模型兼容版本：V8引入预占；V9只新增独立访问日志表；V10只新增隔离模拟交易表，不改变原资金模型。
# 新迁移须重新审查，不能用“>=8”默认批准所有未来版本。
fincore_schema_compatible() {
  case "${1:-unknown}" in 8|9|10) return 0 ;; *) return 1 ;; esac
}
