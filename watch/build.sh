#!/usr/bin/env bash
# 手工构建（无 Gradle）：aapt2 + javac + d8 + zipalign + apksigner。
# 适合 CI：所有路径都可用环境变量覆盖，产物落在 build/（已 gitignore）。
#
# 环境变量：
#   JAVA_HOME            JDK 17 目录（不设则用 PATH 里的 java/javac/keytool/jar）
#   ANDROID_SDK_ROOT     Android SDK 目录（或 ANDROID_HOME / SDK_DIR 三选一）
#   BUILD_TOOLS_VERSION  build-tools 版本，默认自动选 SDK 里最新一个
#   PLATFORM             编译平台，默认 android-27（手表 Android 8.1 / API 27）
#   KEYSTORE             签名 keystore，默认 ./debug.keystore（不存在则生成 debug 签名）
#   APK_OUT              产物路径，默认 build/lisa-watch.apk
set -euo pipefail
cd "$(dirname "$0")"

if [ -n "${JAVA_HOME:-}" ]; then
  export PATH="$JAVA_HOME/bin:$PATH"
fi
for tool in javac keytool jar python3; do
  command -v "$tool" >/dev/null 2>&1 || { echo "missing tool: $tool" >&2; exit 1; }
done

# ---- 定位 Android SDK ----
SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-${SDK_DIR:-}}}"
if [ -z "$SDK" ]; then
  for cand in "$HOME/workspace/tools/android-sdk" "$HOME/Android/Sdk" \
              "$HOME/Library/Android/sdk" /opt/android-sdk /usr/lib/android-sdk; do
    if [ -d "$cand/build-tools" ]; then SDK="$cand"; break; fi
  done
fi
if [ -z "$SDK" ] || [ ! -d "$SDK/build-tools" ]; then
  echo "Android SDK not found; set ANDROID_SDK_ROOT" >&2
  exit 1
fi

# ---- build-tools / platform ----
if [ -n "${BUILD_TOOLS_VERSION:-}" ]; then
  BT="$SDK/build-tools/$BUILD_TOOLS_VERSION"
else
  BT="$(ls -d "$SDK"/build-tools/*/ 2>/dev/null | sort -V | tail -n 1)"
  BT="${BT%/}"
fi
PLATFORM="${PLATFORM:-android-27}"
JAR="$SDK/platforms/$PLATFORM/android.jar"
for f in "$BT/aapt2" "$BT/d8" "$BT/zipalign" "$BT/apksigner" "$JAR"; do
  [ -e "$f" ] || { echo "missing: $f" >&2; exit 1; }
done
echo "SDK=$SDK"
echo "build-tools=$BT platform=$PLATFORM"

KEYSTORE="${KEYSTORE:-debug.keystore}"
APK_OUT="${APK_OUT:-build/lisa-watch.apk}"
mkdir -p build/classes build/dex build/res "$(dirname "$APK_OUT")"
rm -rf build/classes/* build/dex/* build/res/*

"$BT/aapt2" compile --dir res -o build/res/res.zip
"$BT/aapt2" link -o build/unsigned.apk -I "$JAR" \
  --manifest AndroidManifest.xml build/res/res.zip

find src -name '*.java' > build/sources.txt
javac -encoding UTF-8 -source 8 -target 8 -bootclasspath "$JAR" \
  -d build/classes @build/sources.txt

find build/classes -name '*.class' > build/classes.txt
# shellcheck disable=SC2046
"$BT/d8" --lib "$JAR" --output build/dex $(cat build/classes.txt)

python3 - <<'PY'
import zipfile
z = zipfile.ZipFile('build/unsigned.apk', 'a', zipfile.ZIP_DEFLATED)
z.write('build/dex/classes.dex', 'classes.dex')
z.close()
PY

"$BT/zipalign" -f 4 build/unsigned.apk build/aligned.apk

if [ ! -f "$KEYSTORE" ]; then
  echo "generating debug keystore: $KEYSTORE"
  keytool -genkeypair -keystore "$KEYSTORE" -alias debug -keyalg RSA -keysize 2048 \
    -validity 10000 -storepass android -keypass android \
    -dname "CN=Lisa Debug" >/dev/null 2>&1
fi
"$BT/apksigner" sign --ks "$KEYSTORE" --ks-pass pass:android --key-pass pass:android \
  --out "$APK_OUT" build/aligned.apk
"$BT/apksigner" verify "$APK_OUT" && echo SIGN_OK
ls -la "$APK_OUT"
