#!/bin/bash
# 只依赖 aapt2 / javac / d8 / zipalign / apksigner，没有 gradle。
#   TVC_TC  放 android-13.jar、d8.jar、keystore.jks 的目录
#   TVC_BT  build-tools 目录
#   TVC_KS  keystore 路径
#   TVC_KS_PASS / TVC_KEY_PASS  口令；没给就读 $TC/keystore.pass 这一行，别写回脚本
set -e
cd "$(dirname "$0")"

TC=${TVC_TC:-/workspace/源码/toolchain}
AJAR=$TC/android-13.jar
BT=${TVC_BT:-/usr/lib/android-sdk/build-tools/debian}
D8=$TC/d8.jar
KS=${TVC_KS:-$TC/keystore.jks}
OUT=${TVC_OUT:-/workspace/成品/电视推送.apk}

if [ -z "${TVC_KS_PASS:-}" ] && [ -f "$TC/keystore.pass" ]; then
  TVC_KS_PASS=$(head -1 "$TC/keystore.pass")
fi
: "${TVC_KS_PASS:?keystore 口令：export TVC_KS_PASS=...，或写到 $TC/keystore.pass}"
export TVC_KS_PASS
: "${TVC_KEY_PASS:=$TVC_KS_PASS}"
export TVC_KEY_PASS

rm -rf build
mkdir -p build/gen build/classes build/dex

echo "[1/4] aapt2"
$BT/aapt2 compile --dir src/res -o build/compiled.zip
$BT/aapt2 link -o build/base.apk -I $AJAR \
  --manifest src/AndroidManifest.xml --java build/gen \
  --min-sdk-version 23 --target-sdk-version 33 build/compiled.zip

echo "[2/4] javac"
find src build/gen -name '*.java' > build/sources.txt
javac -nowarn -source 8 -target 8 -encoding UTF-8 \
  -bootclasspath $AJAR -d build/classes @build/sources.txt > build/javac.log 2>&1 || { cat build/javac.log; exit 1; }

echo "[3/4] d8"
find build/classes -name '*.class' > build/classes.txt
java -cp $D8 com.android.tools.r8.D8 --release --lib $AJAR --min-api 23 \
  --output build/dex @build/classes.txt 2>&1 | grep -v "^Warning" || true

echo "[4/4] package + sign"
cp build/base.apk build/app.apk
cp build/dex/classes.dex build/classes.dex
(cd build && zip -q app.apk classes.dex)
$BT/zipalign -f 4 build/app.apk build/aligned.apk
rm -f $OUT
$BT/apksigner sign --ks $KS --ks-pass env:TVC_KS_PASS --key-pass env:TVC_KEY_PASS \
  --ks-key-alias ${TVC_KEY_ALIAS:-whale} --v1-signing-enabled true --v2-signing-enabled true \
  --v3-signing-enabled true --out $OUT build/aligned.apk
ls -l $OUT
