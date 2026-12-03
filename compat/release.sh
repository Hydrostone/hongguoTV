#!/usr/bin/env bash
# 在 CI 中把 vida 分支 + 最新上游 release 合并后构建、注入兼容层、签名并发布。
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
src="$root/src"
work="$root/work"

: "${GH_TOKEN:?GH_TOKEN is required}"
: "${GITHUB_REPOSITORY:?GITHUB_REPOSITORY is required}"
: "${ANDROID_HOME:?ANDROID_HOME is required}"
: "${APKTOOL_JAR:?APKTOOL_JAR is required}"
: "${HONGGUOTV_KEYSTORE:?HONGGUOTV_KEYSTORE is required}"
: "${HONGGUOTV_STORE_PASSWORD:?HONGGUOTV_STORE_PASSWORD is required}"
: "${HONGGUOTV_KEY_ALIAS:?HONGGUOTV_KEY_ALIAS is required}"
: "${HONGGUOTV_KEY_PASSWORD:?HONGGUOTV_KEY_PASSWORD is required}"

build_tools="$ANDROID_HOME/build-tools/36.0.0"
android_jar="$ANDROID_HOME/platforms/android-36/android.jar"
expected_cert="eb94e73cb5dcfb50d1a6bd0b24eaabe2b96ed170004957816e9452a64c8f96c7"

cd "$src"
git config user.name "hongguo-compat-bot"
git config user.email "compat-bot@users.noreply.github.com"
git remote add upstream https://github.com/N3urda/hongguoTV.git 2>/dev/null || true
git fetch upstream main --tags --force

upstream_tag="$(git tag -l 'kotlin-v*' --sort=-v:refname | head -n1)"
if [ -z "$upstream_tag" ]; then
  echo "::error::No upstream kotlin-v* tag found"
  exit 1
fi
echo "latest upstream tag: $upstream_tag"
if git merge --no-edit "$upstream_tag"; then
  echo "Merged $upstream_tag cleanly."
else
  git merge --abort 2>/dev/null || true
  echo "::warning::Upstream $upstream_tag conflicts with vida; building current vida HEAD. Merge upstream into vida manually to advance."
fi

version="$(sed -n 's/.*versionName = .*?: "\([^"]*\)".*/\1/p' kotlin-tv/app/build.gradle.kts | head -n1)"
code="$(sed -n 's/.*versionCode = .*?: \([0-9]*\).*/\1/p' kotlin-tv/app/build.gradle.kts | head -n1)"
echo "source version: $version ($code)"
if [[ ! "$version" =~ ^[0-9][0-9A-Za-z.+-]{0,63}$ ]] || [[ ! "$code" =~ ^[0-9]+$ ]]; then
  echo "::error::Invalid source version $version ($code)"
  exit 1
fi

release_tag="kotlin-v$version"
if [ "${FORCE_RELEASE:-false}" = "true" ]; then
  release_tag="kotlin-v$version-compat$code"
fi
if gh release view "$release_tag" --repo "$GITHUB_REPOSITORY" >/dev/null 2>&1; then
  echo "Release $release_tag already exists, nothing to do."
  exit 0
fi

# 发布前播放冒烟：官方接口返回 200 空正文时，宁可暂不发布，也不要让设备自动更新到不可播放的版本。
probe_playback() {
  local ids="${PLAYBACK_PROBE_IDS:-7704857946630409240 7709114791150767128 7709197486451084312}"
  local id output
  for id in $ids; do
    echo "probing episode $id"
    output="$(./kotlin-tv/gradlew -p kotlin-tv :core:run \
      --args="--ladder $id" --console=plain --no-daemon 2>&1)" || true
    printf '%s\n' "$output" | grep -E '^ladder ' || true
    if printf '%s\n' "$output" | grep -qE '^ladder .* q='; then
      return 0
    fi
  done
  return 1
}

if [ "${SKIP_PLAYBACK_PROBE:-false}" != "true" ]; then
  echo "::group::Playback smoke gate"
  if probe_playback; then
    echo "playback probe passed."
    echo "::endgroup::"
  else
    echo "::endgroup::"
    echo "::warning::Playback endpoints returned no model; skip publishing $release_tag until upstream fixes the protocol."
    exit 0
  fi
fi

echo "::group::Gradle build"
./kotlin-tv/gradlew -p kotlin-tv \
  :app:assembleRelease \
  -PlegacyAudio=false --console=plain --no-daemon
echo "::endgroup::"

base="$src/kotlin-tv/app/build/platform/outputs/apk/release/app-universal-release.apk"
if [ ! -f "$base" ]; then
  echo "::error::Universal release APK not found: $base"
  exit 1
fi

rm -rf "$work"
mkdir -p "$work"
echo "::group::Inject compat layer"
java -jar "$APKTOOL_JAR" d -f -r "$base" -o "$work/dec"
if [ "${DEBUG_SMALI:-false}" = "true" ]; then
  tar -czf "$work/dec.tar.gz" -C "$work" dec
  echo "debug smali exported to $work/dec.tar.gz"
  exit 0
fi
python3 "$root/compat/apply_patches.py" "$work/dec" --helper-out "$work/helper-src"
java -jar "$APKTOOL_JAR" b "$work/dec" -o "$work/patched.apk" --no-res

mkdir -p "$work/helper-classes" "$work/helper-dex"
mapfile -t sources < <(find "$work/helper-src" -name '*.java')
javac -encoding UTF-8 -source 8 -target 8 -Xlint:-options \
  -cp "$android_jar" -d "$work/helper-classes" "${sources[@]}"
mapfile -t classes < <(find "$work/helper-classes" -name '*.class')
"$build_tools/d8" --lib "$android_jar" --min-api 21 --output "$work/helper-dex" "${classes[@]}"

dex_name="$(python3 - "$work/patched.apk" <<'PY'
import sys, zipfile
names = set(zipfile.ZipFile(sys.argv[1]).namelist())
index = 1
while ("classes.dex" if index == 1 else "classes%d.dex" % index) in names:
    index += 1
print("classes.dex" if index == 1 else "classes%d.dex" % index)
PY
)"
python3 "$root/compat/repack.py" "$work/patched.apk" "$work/final-unsigned.apk" \
  "$dex_name=$work/helper-dex/classes.dex"
echo "::endgroup::"

echo "::group::Sign and verify"
"$build_tools/apksigner" sign \
  --ks "$HONGGUOTV_KEYSTORE" \
  --ks-pass "pass:$HONGGUOTV_STORE_PASSWORD" \
  --ks-key-alias "$HONGGUOTV_KEY_ALIAS" \
  --key-pass "pass:$HONGGUOTV_KEY_PASSWORD" \
  --min-sdk-version 23 \
  --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled true \
  --out "$work/final.apk" "$work/final-unsigned.apk"

cert="$("$build_tools/apksigner" verify --print-certs "$work/final.apk" \
  | sed -n 's/^Signer #1 certificate SHA-256 digest: //p' | head -n1 | tr -d ' ')"
if [ "$cert" != "$expected_cert" ]; then
  echo "::error::Unexpected signer certificate: $cert"
  exit 1
fi

badging="$("$build_tools/aapt2" dump badging "$work/final.apk")"
package_line="$(printf '%s\n' "$badging" | head -n1)"
pkg="$(printf '%s\n' "$package_line" | sed -n "s/^package: name='\([^']*\)'.*/\1/p")"
apk_code="$(printf '%s\n' "$package_line" | sed -n "s/^package: name='[^']*' versionCode='\([^']*\)'.*/\1/p")"
apk_name="$(printf '%s\n' "$package_line" | sed -n "s/^package: name='[^']*' versionCode='[^']*' versionName='\([^']*\)'.*/\1/p")"
min_sdk="$(printf '%s\n' "$badging" | sed -n "s/.*sdkVersion:'\([0-9]*\)'.*/\1/p" | head -n1)"
min_sdk="${min_sdk:-23}"
if [ "$pkg" != "com.hongguotv.nativeapp" ] || [ "$apk_code" != "$code" ] || [ "$apk_name" != "$version" ] || [ "$min_sdk" != "23" ]; then
  echo "::error::Bad APK metadata: $pkg $apk_code $apk_name sdk=$min_sdk"
  exit 1
fi
echo "verified: $pkg $apk_name ($apk_code) minSdk=$min_sdk cert=$cert"
echo "::endgroup::"

asset="hongguotv-kotlin-$version-android6.apk"
cp "$work/final.apk" "$work/$asset"
(
  cd "$work"
  sha256sum "$asset" > SHA256SUMS
)

python3 - "$work/$asset" "$version" "$apk_code" "$min_sdk" "$release_tag" "$asset" "$work/update.json" <<'PY'
import hashlib, json, os, sys
apk, version, code, min_sdk, tag, name, out = sys.argv[1:8]
entry = {
    "name": name,
    "size": os.path.getsize(apk),
    "sha256": hashlib.sha256(open(apk, "rb").read()).hexdigest(),
}
meta = {
    "schema": 1,
    "packageName": "com.hongguotv.nativeapp",
    "versionCode": int(code),
    "versionName": version,
    "minSdk": int(min_sdk),
    "tag": tag,
    "apk": entry,
    "platformApk": entry,
    "notes": "已自动注入 VIDA 兼容层，支持免 PC 静默更新。",
}
with open(out, "w", encoding="utf-8") as stream:
    json.dump(meta, stream, ensure_ascii=False, indent=2)
    stream.write("\n")
PY

if ! gh api "repos/N3urda/hongguoTV/releases/tags/kotlin-v$version" --jq .body > "$work/notes.md" 2>/dev/null; then
  : > "$work/notes.md"
fi
{
  printf '\n\n---\n\n'
  printf '兼容层已自动注入；本仓库安装包使用 VIDA 签名，可通过 root 静默更新。\n'
} >> "$work/notes.md"

gh release create "$release_tag" \
  "$work/$asset" "$work/update.json" "$work/SHA256SUMS" \
  --repo "$GITHUB_REPOSITORY" \
  --title "hongguoTV $version (compat)" \
  --notes-file "$work/notes.md" \
  --latest
echo "Published $release_tag"
