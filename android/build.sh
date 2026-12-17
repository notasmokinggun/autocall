#!/bin/bash
set -e
cd "$(dirname "$0")"
SDK=/usr/lib/android-sdk
BT=$SDK/build-tools/29.0.3
JAR=$SDK/platforms/android-23/android.jar
rm -rf build && mkdir -p build/gen build/obj build/apk
aapt package -f -m -J build/gen -M AndroidManifest.xml -S res -I $JAR
javac --release 8 -nowarn -d build/obj -classpath $JAR -sourcepath "src:build/gen" src/in/riyadesk/console/*.java build/gen/in/riyadesk/console/R.java 2>&1 | grep -v "warning\|^Note" || true
dalvik-exchange --dex --output=build/apk/classes.dex build/obj
aapt package -f -M AndroidManifest.xml -S res -A assets -I $JAR -F build/unsigned.apk build/apk
zipalign -f 4 build/unsigned.apk build/aligned.apk
export KP="${KEYSTORE_PASS:-riyadesk}"
[ -f riyadesk.keystore ] || keytool -genkeypair -keystore riyadesk.keystore -alias riyadesk -keyalg RSA -keysize 2048 -validity 10000 -storepass "$KP" -keypass "$KP" -dname "CN=Riya Desk, O=Riya Desk, C=IN" >/dev/null 2>&1
apksigner sign --ks riyadesk.keystore --ks-pass env:KP --key-pass env:KP --out build/RiyaDesk.apk build/aligned.apk
apksigner verify --print-certs build/RiyaDesk.apk | head -2
ls -la build/RiyaDesk.apk
