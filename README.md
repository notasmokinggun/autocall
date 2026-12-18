# Autocall

AI calling agents for Indian businesses. The agent answers the phone in Hindi, English and Hinglish, takes orders from your real menu, and sends them to your counter. Autocall is sold as two services:

- **Autocall Phone** (small businesses): one Android phone answers the business's calls. The menu, rules, orders, callbacks and settings are all stored on that phone. Code in `phone/`.
- **Autocall Business** (larger businesses): we run the agent for you and connect it to your POS. Staff use the Autocall desktop app on Mac and Windows. Code in `app/` and `desktop/`.

## What's in this repo

- `site/` - the marketing website (`src.html`; fonts are inlined at build time).
- `phone/` - the Autocall Phone Android app (Kotlin, Gradle) and the optional Google Apps Script POS add-on in `phone/pos/`. See `phone/README.md`.
- `app/` - the Autocall Business console: today's orders, callbacks, practice calls with the agent, agent setup, menu and settings. One HTML file built with esbuild.
- `desktop/` - the console packaged for macOS and Windows with Electron.
- `version.json` - the latest Autocall desktop version. The desktop apps read it every few hours and show a banner when a newer one is out.

## Build

```
cd app && npm ci && node build.mjs                                       # console -> app/dist/index.html
cd desktop && npm ci && cp ../app/dist/index.html ui/ && node pack.cjs   # Mac + Windows
cd phone/android && gradle assembleRelease                               # Autocall Phone APK (Gradle 8.9, JDK 17)
```

## Releases

Push a tag such as `v1.0.1`. The workflows build the Autocall Phone APK and the Autocall Mac and Windows apps and attach them to a GitHub release. Bump `version.json` at the same time so installed desktop apps offer the update.

Android updates only install over the old app when they are signed with the same key: add the keystore as the `ANDROID_KEYSTORE_B64` secret (base64) and its password as `ANDROID_KEYSTORE_PASS`.
