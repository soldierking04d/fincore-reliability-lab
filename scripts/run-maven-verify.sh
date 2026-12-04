#!/usr/bin/env bash
set -euo pipefail

project_dir="$(cd "$(dirname "$0")/.." && pwd)"
cd "$project_dir"

# 本机默认 PATH 仍可能指向 Java 8；自动切到受支持的 JDK 21，避免本地验证误报失败。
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

build_log="$(mktemp)"
trap 'rm -f "$build_log"' EXIT

set +e
./mvnw --batch-mode "$@" 2>&1 | tee "$build_log"
maven_status=${PIPESTATUS[0]}
set -e

# clean 会删除 target，因此只在 Maven 完成后归档完整日志。
mkdir -p target
cp "$build_log" target/maven-verify.log

if grep -Eq 'aktStatus is NULL|maximum Iterations exceeded|Error while processing .*\.java' "$build_log"; then
  echo "静态分析器出现内部处理错误；即使 Maven 返回成功也拒绝本次构建。" >&2
  exit 1
fi

exit "$maven_status"
