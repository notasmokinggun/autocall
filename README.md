# Riya Desk

AI calling agents for Indian businesses, built and run for you. Riya answers the phone in Hindi, English and Hinglish, takes orders from your real menu, and sends them to your counter.

## What's in this repo

- `site/` - the marketing website (`src.html`; fonts are inlined at build time).
- `app/` - the Riya Desk console: today's orders, callbacks, practice calls with the agent, agent setup, menu and settings. One HTML file built with esbuild.
- `desktop/` - the console packaged for macOS and Windows with Electron.
- `android/` - the console packaged as an Android app (WebView with speech in and out).
- `version.json` - the latest version. The apps read it every few hours and show a banner when a newer one is out.

## Build

```
cd app && npm ci && node build.mjs            # console -> app/dist/index.html
cd desktop && npm ci && cp ../app/dist/index.html ui/ && node pack.cjs   # Mac + Windows
cd android && cp ../app/dist/index.html assets/ && bash build.sh         # Android APK
```

## Releases

Push a tag such as `v1.0.1` and the Release workflow builds the Mac, Windows and Android apps and attaches them to a GitHub release. Bump `version.json` at the same time so installed apps offer the update.

For Android updates to install over the old app, keep the same signing key: add it as the `ANDROID_KEYSTORE_B64` secret (base64 of the keystore) and its password as `ANDROID_KEYSTORE_PASS`.

## The agent

The console has two brains. With an Anthropic API key in Settings it uses Claude with tools to place orders, request callbacks and end calls. Without a key it uses a built-in rule-based demo brain. Every order is checked against the menu, floors, hours and limits before it is placed.
