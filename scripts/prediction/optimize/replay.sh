#!/usr/bin/env bash
set -euo pipefail

if [[ $# -lt 4 || $# -gt 5 || ! ${4-} =~ ^(fresh|seeded|learning)$ || ( $# -eq 5 && $5 != --serve ) ]]; then
    printf '%s\n' '使い方: replay.sh INPUT SKK-JISYO.L OUTPUT_DIR fresh|seeded|learning [--serve]' >&2
    exit 2
fi
here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
root=$(cd -- "$here/../../.." && pwd)
input=$(realpath -e -- "$1")
dictionary=$(realpath -e -- "$2")
mkdir -p -- "$3"
output=$(realpath -e -- "$3")

stage=$(mktemp -d "${TMPDIR:-/tmp}/skk-sentence-replay.XXXXXXXX")
trap 'rm -rf -- "$stage"' EXIT
# 測定用パッチは一時コピーにだけ適用します。
tar --exclude=.git --exclude=.gradle --exclude=.kotlin --exclude=build -C "$root" -cf - . |
    tar -C "$stage" -xf -
if [[ -s "$here/ranker.patch" ]]; then
    patch -s -d "$stage" -p1 < "$here/ranker.patch"
fi
test_sources="$stage/app/src/test/java/se/haya/skk/dictionary"
mkdir -p -- "$test_sources"
cp -- "$here/SentenceReplay.kt" "$here/SentenceReplayTest.kt" "$test_sources"
if [[ ${5-} == --serve ]]; then
    mkdir -p -- "$output/requests"
fi
config="$stage/sentence-replay.config"
printf '%s\n' "$input" "$dictionary" "$root/scripts/prediction/fixtures/personal.skk" "$output" "$4" "${5-}" > "$config"
export JAVA_HOME="${JAVA_HOME:-/usr/lib/jvm/java-17-openjdk-amd64}"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
cd -- "$stage"
"${SKK_REPLAY_GRADLE:-./gradlew}" --offline --max-workers=2 --console=plain -I "$here/replay.init.gradle" :app:testDebugUnitTest \
    "-PpredictionOptimizeConfig=$config" --tests se.haya.skk.dictionary.SentenceReplayTest > "$output/gradle.log" 2>&1 || {
    test_result=app/build/test-results/testDebugUnitTest/TEST-se.haya.skk.dictionary.SentenceReplayTest.xml
    if [[ -f "$test_result" ]]; then cp -- "$test_result" "$output/test-result.xml"; fi
    printf '実行に失敗しました。%s を確認してください。\n' "$output/gradle.log" >&2
    exit 1
}
cp -- app/build/test-results/testDebugUnitTest/TEST-se.haya.skk.dictionary.SentenceReplayTest.xml "$output/test-result.xml"
