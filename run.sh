#!/usr/bin/env bash
# Hört den OPSUCHT-Auktions-Stream mit, legt Verkäufe unter data/sales/ ab, sammelt alle 10 Minuten
# die aktuellen Angebote unter data/listings/ und veröffentlicht ah-stats.json, ah-history.json und
# ah-listings.json auf dem Branch "out". Alles wird dauerhaft behalten.
set -uo pipefail

RUN_MINUTES="${RUN_MINUTES:-345}"
GSON_URL="https://repo1.maven.org/maven2/com/google/code/gson/gson/2.15.0/gson-2.15.0.jar"
GSON_SHA256="96d3dd843dc2911de01cdabcd50064cb9e860353102a0a78c96fd833d396fc7d"
WORK="${RUNNER_TEMP:-/tmp}/ledger"
JBIN="${JAVA_HOME_21_X64:-${JAVA_HOME:-/usr}}/bin"

mkdir -p "$WORK/cls" "$WORK/out" data/sales data/listings
curl -fsSL --retry 3 -o "$WORK/gson.jar" "$GSON_URL"
echo "$GSON_SHA256  $WORK/gson.jar" | sha256sum -c - || exit 1
"$JBIN/javac" -nowarn -encoding UTF-8 -d "$WORK/cls" -cp "$WORK/gson.jar" src/*.java || exit 1
CP="$WORK/cls:$WORK/gson.jar"
MAIN=de.randomauto.multimodserver.Ledger

git config user.name "github-actions[bot]"
git config user.email "41898283+github-actions[bot]@users.noreply.github.com"

publish() {
  "$JBIN/java" -cp "$CP" $MAIN listings data/listings || echo "listings: Abruf fehlgeschlagen"
  "$JBIN/java" -cp "$CP" $MAIN build data/sales "$WORK/out" data/listings || return 0
  local s h l tree commit
  s=$(git hash-object -w "$WORK/out/ah-stats.json")
  h=$(git hash-object -w "$WORK/out/ah-history.json")
  l=$(git hash-object -w "$WORK/out/ah-listings.json")
  tree=$(printf '100644 blob %s\tah-history.json\n100644 blob %s\tah-listings.json\n100644 blob %s\tah-stats.json\n' "$h" "$l" "$s" | git mktree)
  commit=$(git commit-tree "$tree" -m "notes")
  git push -q -f origin "$commit:refs/heads/out" || echo "out: push fehlgeschlagen"
}

save() {
  git add data/sales data/listings
  git diff --cached --quiet && return 0
  git commit -q -m "notes"
  for i in 1 2 3; do
    git push -q && return 0
    sleep 5
    git pull -q --rebase --autostash
  done
  echo "main: push fehlgeschlagen"
}

"$JBIN/java" -cp "$CP" $MAIN collect data/sales $((RUN_MINUTES * 60)) &
PID=$!
publish
n=0
while kill -0 "$PID" 2>/dev/null; do
  for _ in $(seq 60); do
    kill -0 "$PID" 2>/dev/null || break
    sleep 10
  done
  n=$((n + 1))
  publish
  if [ $((n % 3)) -eq 0 ]; then save; fi
done
wait "$PID"
publish
save
