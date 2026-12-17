#!/bin/bash
# 构建 ApkInstaller：aapt2 -> javac -> d8(+zxing) -> aapt add -> zipalign -> apksigner
# 可用环境变量覆盖默认路径：
#   BUILD_TOOLS  Android build-tools 目录（含 aapt2 / aapt / d8 / zipalign / apksigner）
#   PLATFORM_JAR android.jar（API 28+ 即可）
#   ZXING_JAR    zxing core jar（仅用于生成二维码）
#   KEYSTORE / KS_PASS / KEY_ALIAS / KEY_PASS
set -e
ROOT="$(cd "$(dirname "$0")" && pwd)"
cd "$ROOT"

BUILD_TOOLS="${BUILD_TOOLS:-/c/Android/Sdk/build-tools/35.0.0}"
PLATFORM_JAR="${PLATFORM_JAR:-/c/Android/Sdk/platforms/android-34/android.jar}"
ZXING_JAR="${ZXING_JAR:-$HOME/.gradle/caches/modules-2/files-2.1/com.google.zxing/core/3.5.3/ca1349214a356cd7958651b2d5a0e1f3811a9c4b/core-3.5.3.jar}"
KEYSTORE="${KEYSTORE:-$HOME/.android/debug.keystore}"
KS_PASS="${KS_PASS:-android}"
KEY_ALIAS="${KEY_ALIAS:-androiddebugkey}"
KEY_PASS="${KEY_PASS:-android}"
OUT="$ROOT/ApkInstaller-v1.0.apk"

# 原生 exe 需要 Windows 路径；非 Git Bash 平台原样返回。
wpath() {
    if command -v cygpath >/dev/null 2>&1; then
        cygpath -w "$1"
    else
        printf '%s' "$1"
    fi
}

# Windows 版 build-tools 带 .exe/.bat 后缀，其它平台没有。
pick_tool() {
    if [ -e "$BUILD_TOOLS/$1.exe" ]; then printf '%s' "$BUILD_TOOLS/$1.exe"
    elif [ -e "$BUILD_TOOLS/$1.bat" ]; then printf '%s' "$BUILD_TOOLS/$1.bat"
    else printf '%s' "$BUILD_TOOLS/$1"; fi
}
AAPT2="$(pick_tool aapt2)"
AAPT="$(pick_tool aapt)"
D8="$(pick_tool d8)"
ZIPALIGN="$(pick_tool zipalign)"
APKSIGNER="$(pick_tool apksigner)"

for f in "$AAPT2" "$AAPT" "$D8" "$ZIPALIGN" "$APKSIGNER" "$PLATFORM_JAR" "$ZXING_JAR" "$KEYSTORE"; do
    [ -e "$f" ] || { echo "缺少依赖: $f（可用环境变量覆盖，见脚本顶部说明）" >&2; exit 1; }
done

rm -rf build
mkdir -p build/gen build/classes build/dex

"$AAPT2" compile --dir res -o build/res.zip
"$AAPT2" link -o build/base.apk -I "$(wpath "$PLATFORM_JAR")" --manifest AndroidManifest.xml \
    --java build/gen --min-sdk-version 28 --target-sdk-version 28 build/res.zip

find src -name "*.java" > build/sources.txt
echo build/gen/com/raozh/apkinstaller/R.java >> build/sources.txt
javac -source 8 -target 8 -bootclasspath "$(wpath "$PLATFORM_JAR")" -encoding UTF-8 \
    -cp "$(wpath "$ZXING_JAR")" -d build/classes @build/sources.txt

jar --create --file build/app-classes.jar -C build/classes .

# d8 35.0.0 不接受目录输入，先打成 jar 再 dex；同时把 zxing 一起 dex 进来
"$D8" --release --lib "$(wpath "$PLATFORM_JAR")" --min-api 28 \
    --output "$(wpath "$ROOT/build/dex")" \
    "$(wpath "$ROOT/build/app-classes.jar")" "$(wpath "$ZXING_JAR")"

( cd build/dex && "$AAPT" add ../base.apk classes.dex >/dev/null )
"$ZIPALIGN" -f 4 build/base.apk build/aligned.apk
"$APKSIGNER" sign --ks "$(wpath "$KEYSTORE")" --ks-pass "pass:$KS_PASS" \
    --key-pass "pass:$KEY_PASS" --ks-key-alias "$KEY_ALIAS" \
    --out "$(wpath "$OUT")" "$(wpath "$ROOT/build/aligned.apk")"
rm -f "$OUT.idsig"
ls -l "$OUT"
