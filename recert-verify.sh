#!/usr/bin/env bash
# 维修后再认证（feature-4）端到端验证：默认访问 http://127.0.0.1:8080
# 用法：先启动服务（docker compose up --build 或 mvn spring-boot:run），再执行 ./recert-verify.sh
set -euo pipefail
cd "$(dirname "$0")"
export FAB_BASE="${FAB_BASE:-http://127.0.0.1:8080}"

PY="${PY:-python3}"
if [ -x /opt/python-3.12/bin/python3 ]; then
  PY=/opt/python-3.12/bin/python3
fi

for i in $(seq 1 40); do
  if curl -fsS -m 2 -X POST "$FAB_BASE/api/auth/login" \
      -H 'Content-Type: application/json' \
      -d '{"username":"engineer","password":"engineer123"}' >/dev/null 2>&1; then
    echo "服务可用且 engineer 账号已就绪：$FAB_BASE"
    break
  fi
  echo "等待服务启动/种子完成... ($i/40)"
  sleep 2
done

"$PY" recert-verify.py "$@"
