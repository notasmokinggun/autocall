#!/bin/bash
# Installs Autocall on the Android phone plugged in over USB and switches on
# everything it needs, so nothing has to be tapped through on the phone.
set -euo pipefail
cd "$(dirname "$0")"

ADB="${ADB:-/opt/homebrew/share/android-commandlinetools/platform-tools/adb}"
[ -x "$ADB" ] || ADB="$(command -v adb || true)"
[ -n "$ADB" ] || { echo "adb not found. Install Android platform-tools first."; exit 1; }

PKG=com.autocall.phone
APK=android/app/build/outputs/apk/debug/app-debug.apk
[ -f "$APK" ] || { echo "No APK yet. Build it with: (cd android && ./gradlew assembleDebug)"; exit 1; }

if [ "$("$ADB" get-state 2>/dev/null || true)" != "device" ]; then
  echo "No phone found. Plug it in, switch on USB debugging, and tap Allow on the phone."
  exit 1
fi
echo "Phone: $("$ADB" shell getprop ro.product.manufacturer | tr -d '\r') $("$ADB" shell getprop ro.product.model | tr -d '\r'), Android $("$ADB" shell getprop ro.build.version.release | tr -d '\r')"

echo "1/5 Installing the app (and granting microphone and phone permissions)"
"$ADB" install -r -g "$APK"

echo "2/5 Making Autocall the default phone app"
"$ADB" shell cmd role add-role-holder android.app.role.DIALER "$PKG" 2>/dev/null \
  || "$ADB" shell telecom set-default-dialer "$PKG" \
  || echo "   Could not set it automatically. Open Autocall and tap 'Make it the default phone app'."

echo "3/5 Switching on the accessibility service (lets the app hear the call)"
SVC="$PKG/$PKG.A11yService"
CUR="$("$ADB" shell settings get secure enabled_accessibility_services | tr -d '\r')"
if [[ "$CUR" != *"$SVC"* ]]; then
  if [ -z "$CUR" ] || [ "$CUR" = "null" ]; then NEW="$SVC"; else NEW="$CUR:$SVC"; fi
  "$ADB" shell settings put secure enabled_accessibility_services "$NEW"
fi
"$ADB" shell settings put secure accessibility_enabled 1

echo "4/5 Exempting the app from battery optimisation"
"$ADB" shell cmd deviceidle whitelist "+$PKG" >/dev/null || true

echo "5/5 Sending settings"
if [ -f config.local.properties ]; then
  # Debug builds allow run-as, which writes straight into the app's private folder.
  if "$ADB" shell "run-as $PKG sh -c 'cat > files/config.properties'" < config.local.properties 2>/dev/null; then
    echo "   Settings copied into the app."
  else
    "$ADB" shell am start -n "$PKG/.MainActivity" >/dev/null; sleep 2
    "$ADB" push config.local.properties "/sdcard/Android/data/$PKG/files/config.properties" >/dev/null
    echo "   Settings copied to the app's storage folder."
  fi
else
  echo "   No config.local.properties here, so keys must be typed into the app."
fi

# No force-stop here: Android switches an app's accessibility service off when the
# app is force-stopped. Reopening the main screen from scratch is enough: it imports
# the settings file when it comes up.
"$ADB" shell am start -n "$PKG/.MainActivity" --activity-clear-task >/dev/null
echo "Done. Autocall is open on the phone. Tap 'Check connections', then try a test conversation."

