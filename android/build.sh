#!/usr/bin/env bash
# 一键构建安卓安装包，版本号自动跟随网站 version.json
set -e
ROOT="$(cd "$(dirname "$0")" && pwd)"
PROJ="$(cd "$ROOT/.." && pwd)"
JDK=/tmp/jdk-17.0.21.1+2
[ -x "$JDK/bin/javac" ] || JDK=/tmp/jdk-17.0.21.1+2
SDK=/tmp/androidsdk
BT=$SDK/build-tools/34.0.0
AJ=$SDK/platforms/android-35/android.jar
export JAVA_HOME=$JDK
export PATH=$JDK/bin:$PATH

VER=$(python3 -c "import json;print(json.load(open('$PROJ/version.json'))['v'])")
CUR=$(cat "$ROOT/build-number.txt" 2>/dev/null | tr -d '[:space:]')
[ -z "$CUR" ] && CUR=0
JSON_CODE=$(python3 -c "import json;print(int(json.load(open('$PROJ/version.json')).get('apkCode',0) or 0))" 2>/dev/null || echo 0)
if [ "$JSON_CODE" -ge "$CUR" ] && [ "$JSON_CODE" -gt 0 ]; then
  CODE=$JSON_CODE
else
  CODE=$((CUR + 1))
fi
echo "$CODE" > "$ROOT/build-number.txt"

sed -i "s/android:versionCode=\"[0-9]*\"/android:versionCode=\"$CODE\"/; s/android:versionName=\"[^\"]*\"/android:versionName=\"$VER\"/" "$ROOT/AndroidManifest.xml"

cd "$ROOT"
rm -rf build
mkdir -p build/gen build/classes build/dex
"$BT/aapt2" compile --dir res -o build/res.zip
"$BT/aapt2" link -o build/base.apk -I "$AJ" --manifest AndroidManifest.xml -R build/res.zip \
  --java build/gen --min-sdk-version 24 --target-sdk-version 34 --auto-add-overlay
javac -source 8 -target 8 -bootclasspath "$AJ" -classpath "$AJ" -d build/classes \
  $(find java build/gen -name "*.java") 2>&1 | grep -v "^Note" || true
"$BT/d8" --release --lib "$AJ" --output build/dex $(find build/classes -name "*.class")
cp build/base.apk build/app-unsigned.apk
( cd build/dex && zip -q -X ../app-unsigned.apk classes.dex )
"$BT/zipalign" -f -p 4 build/app-unsigned.apk build/app-aligned.apk
"$BT/apksigner" sign --ks "$ROOT/glass-release.jks" --ks-pass pass:glasscorridor \
  --key-pass pass:glasscorridor --out build/app-release.apk build/app-aligned.apk
"$BT/apksigner" verify build/app-release.apk

mkdir -p "$PROJ/apk"
cp build/app-release.apk "$PROJ/apk/glass-corridor-latest.apk"
cp build/app-release.apk "$PROJ/apk/glass-corridor-$VER.apk"
echo "OK version=$VER code=$CODE"
ls -la "$PROJ/apk/glass-corridor-latest.apk"
