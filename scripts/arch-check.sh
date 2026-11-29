#!/bin/sh
# 依赖方向检查。
#
# 只查"源码依赖"，不查运行时。规则来自 docs/ARCHITECTURE.md §2：
#   依赖只能由外向内，内层 = framework，零 Android 依赖。
#
# 规则 1/2 现在是 0 违规，违规即失败；
# 规则 3（ui -> data）存量大，只许减不许增，基线在 arch-baseline.txt；
# 规则 4 只对"没人用的抽象"报警告，不拦构建。
#
# 用 find + grep 而不是 grep --include：本地是 BusyBox grep，不认 --include。

set -e
cd "$(dirname "$0")/.."

fail=0

# 在若干目录下的 .kt 里找匹配行；输出 "path:line:内容"
scan() {
  pattern="$1"
  shift
  find "$@" -name '*.kt' -exec grep -nE "$pattern" {} + 2>/dev/null || true
}

echo "== 规则 1：framework 不许依赖 Android / app =="
HITS=$(scan '^import (android\.|androidx\.|com\.simplechat\.)' framework/src/main)
if [ -n "$HITS" ]; then
  echo "$HITS"
  echo "::error::framework 出现 Android / app 依赖"
  fail=1
else
  echo "OK（0 处）"
fi

echo "== 规则 2：bridge / log / debug / memory 不许依赖 ui =="
HITS=$(scan '^import com\.simplechat\.app\.ui\.' \
  android/app/src/main/java/com/simplechat/app/bridge \
  android/app/src/main/java/com/simplechat/app/log \
  android/app/src/main/java/com/simplechat/app/debug \
  android/app/src/main/java/com/simplechat/app/memory)
if [ -n "$HITS" ]; then
  echo "$HITS"
  echo "::error::内层包反向依赖了 ui"
  fail=1
else
  echo "OK（0 处）"
fi

echo "== 规则 3（棘轮）：ui 依赖 data 的条数只许减不许增 =="
BASE=$(tr -d ' \n' < scripts/arch-baseline.txt 2>/dev/null)
BASE=${BASE:-0}
NOW=$(scan '^import com\.simplechat\.app\.data\.' android/app/src/main/java/com/simplechat/app/ui | wc -l | tr -d ' ')
echo "基线 $BASE / 当前 $NOW"
if [ "$NOW" -gt "$BASE" ]; then
  echo "::error::ui -> data 依赖增加了 $((NOW - BASE)) 条（$BASE -> $NOW），先降下来再提交"
  fail=1
fi

echo "== 规则 4：entity/ 里的类型必须在 entity/ 之外被引用 =="
for f in framework/src/main/kotlin/mychat/framework/entity/*.kt; do
  [ -e "$f" ] || continue
  NAME=$(basename "$f" .kt)
  REF=$(find framework/src/main android/app/src/main -name '*.kt' \
    -exec grep -lE "\b$NAME\b" {} + 2>/dev/null | grep -v '/entity/' || true)
  if [ -z "$REF" ]; then
    echo "::warning::entity/$NAME.kt 没有任何外部引用（未接线的抽象）"
  fi
done

if [ "$fail" -ne 0 ]; then
  exit 1
fi
echo "== 全部通过 =="
