#!/bin/bash
# Starts the direct call-audio helper on the phone plugged in over USB.
#
# With the helper running, the assistant hears the caller straight from the call, not
# through the microphone: noise in the room cannot get in, and the caller can interrupt.
# Without it, Autocall falls back to the loudspeaker and microphone.
#
# Run this again after the phone restarts, and after installing a new version of the app.
# USB debugging has to stay switched on in the phone's developer options.
set -euo pipefail
cd "$(dirname "$0")"

ADB="${ADB:-/opt/homebrew/share/android-commandlinetools/platform-tools/adb}"
[ -x "$ADB" ] || ADB="$(command -v adb || true)"
[ -n "$ADB" ] || { echo "adb not found. Install Android platform-tools first."; exit 1; }
PKG=com.autocall.phone

if [ "$("$ADB" get-state 2>/dev/null || true)" != "device" ]; then
  echo "No phone found. Plug it in, switch on USB debugging, and tap Allow on the phone."
  exit 1
fi

APK="$("$ADB" shell pm path "$PKG" | head -1 | cut -d: -f2 | tr -d '\r')"
[ -n "$APK" ] || { echo "Autocall is not installed on this phone. Run ./setup-phone.sh first."; exit 1; }

# A fresh secret each time. The helper hands it to the app, and only the app may connect.
TOKEN="$(openssl rand -hex 16)"

# Stop an earlier helper, if one is still running. The pattern is written so that it does
# not match the command line of the shell running this very line: with a plain pattern
# that shell can find and kill itself before it reaches the helper, which then lives on,
# keeps the port, and the new helper cannot start.
HELPER="app_process / [${PKG:0:1}]${PKG:1}.Bridge"
"$ADB" shell "pkill -f '$HELPER'" >/dev/null 2>&1 || true
for _ in 1 2 3 4 5; do
  "$ADB" shell "pgrep -f '$HELPER'" >/dev/null 2>&1 || break
  sleep 1
done
# setsid: the helper has to outlive this USB connection
"$ADB" shell "CLASSPATH=$APK nohup setsid app_process / $PKG.Bridge $TOKEN $PKG >/dev/null 2>&1 &"
sleep 3

if "$ADB" shell "pgrep -f '$HELPER'" >/dev/null 2>&1; then
  echo "The direct call-audio helper is running."
  "$ADB" shell "tail -1 /data/local/tmp/autocall_bridge.log" | cut -c17-
  echo "Autocall's home screen should now say the caller is heard on the direct line."
else
  echo "The helper did not stay running. Its last words:"
  "$ADB" shell "tail -3 /data/local/tmp/autocall_bridge.log" || true
  exit 1
fi
