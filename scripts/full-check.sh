#!/usr/bin/env bash
set -euo pipefail
project_dir="$(cd "$(dirname "$0")/.." && pwd)"
cd "$project_dir"

current_java_version="$(java -version 2>&1 | head -n 1 || true)"
if [[ "$current_java_version" != *'"21.'* ]]; then
  for candidate in \
    "${JAVA_HOME:-}" \
    "$([[ -x /usr/libexec/java_home ]] && /usr/libexec/java_home -v 21 2>/dev/null || true)" \
    "/opt/homebrew/opt/openjdk@21" \
    "/usr/local/opt/openjdk@21" \
    "/Library/Java/JavaVirtualMachines/openjdk-21.jdk/Contents/Home"; do
    if [[ -n "$candidate" && -x "$candidate/bin/java" ]]; then
      candidate_version="$("$candidate/bin/java" -version 2>&1 | head -n 1 || true)"
      if [[ "$candidate_version" == *'"21.'* ]]; then
        export JAVA_HOME="$candidate"
        export PATH="$candidate/bin:$PATH"
        break
      fi
    fi
  done
fi

./scripts/verify-code-conventions.sh
./scripts/verify-ai-governance.sh
./scripts/verify-governance.sh
./scripts/verify-core.sh
java scripts/ValidateProject.java .

if ! command -v docker >/dev/null 2>&1; then
  echo "Docker is unavailable; JDK verification passed, container verification skipped." >&2
  exit 2
fi

docker compose --profile test run --rm app-test
docker compose up --build --abort-on-container-exit lab-runner
test -s reports/latest-scenario.json
echo "Full FinCore verification passed"
