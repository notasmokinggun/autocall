# Autocall: an Android phone that answers your business line and takes orders

A customer calls your number. An Android phone running Autocall answers, an assistant
takes the order in Hinglish (or Hindi, or English), and the order appears in the app's
**Orders** screen for your staff. Everything the assistant works from is set up and
stored on the phone itself: your business details, your menu, your orders and the list
of customers to call back. No server, spreadsheet or POS is needed. A Google Sheets POS
can be connected if you have one, but it is optional.

```
caller ──SIM──> Android phone (Autocall)
                  speech-to-text (Sarvam) -> Claude -> text-to-speech (Sarvam)
                  menu, settings, orders, call-backs: kept on the phone
                  └── optional ──> Google Sheets POS (pos/phone.gs): menu import, copies of orders
```

What you need:

- An Android phone (Android 8 or newer) with a SIM for your business number, and internet.
- An Anthropic API key (Claude takes the order): console.anthropic.com, API keys.
- A Sarvam AI key (speech to text and the voice): dashboard.sarvam.ai, API keys.

Keys are typed into the app and stored only in the app's private storage on the phone.
They are never put in the code, in a settings export, or in the call log.

## Set up the phone (about 15 minutes)

Install the APK (from the latest release, or build it, see below). Open **Autocall**.
Until everything is ready, the home screen says **Not ready for calls** and lists what
is left, in order. Work down the list:

1. **Name your business.** Settings, Business: the name callers hear, the kind of
   business (cafe, bakery, pharmacy...), opening hours, how the assistant speaks
   (Hinglish, Hindi or English), the greeting, and extra instructions (anything
   callers ask that the menu does not say: your address, offers, how long an order
   takes). Under Orders: pickup and/or delivery, where you deliver, minimum order,
   how customers pay. Tap **Save**.
2. **Add your menu.** The list icon in the top bar opens the Menu. Tap **Add an item**
   for each thing you sell: name, price in rupees, and optionally a category, other
   names callers use ("chai" for "Masala Tea"), and a quantity price ("₹45 each from
   5"). Tap an item later to change its price, mark it **sold out** for today, or
   delete it. The assistant sells only what is on this list, at these prices. The app
   does not answer calls while the menu is empty.
3. **Add your API keys.** Settings, API keys: the Anthropic key and the Sarvam key.
4. **Make Autocall the default phone app.** Tap the button on the checklist and accept.
   Android lets only the default phone app answer calls. To go back later: Android
   Settings, Apps, Default apps, Phone app.
5. **Allow the microphone and calls**, and switch on **Autocall audio** in Android's
   accessibility settings (Android mutes the microphone for apps during a call
   otherwise; the service does nothing else). On Android 13 and newer a sideloaded app
   first needs "Allow restricted settings" (App info, the ⋮ menu).
6. Tap **Check connections**, then **Test conversation** and place an order by talking
   to the phone. A test order shows in Orders, marked "(test)".

When the checklist is done the home screen says **Ready for calls**. Calls are answered
after 1.5 seconds (Settings, Calls). The **Answer calls automatically** switch on the
home screen turns the assistant off and on.

### Setting up from a computer instead

With USB debugging on and the phone plugged in:

```bash
cp config.example.properties config.local.properties   # fill in keys and details; never commit it
./setup-phone.sh
```

It installs the APK, grants the permissions, makes Autocall the phone app, tries to
switch on the accessibility service, and hands the settings to the app, which keeps
them in its private storage and deletes the file. The menu is still added on the phone,
or brought in with a setup file.

## Daily use

- **Orders** (the receipt icon): today's orders, newest first, with the items, total,
  pickup or where to deliver, and the customer's number. **Mark done** once it is
  made. Above them, **To call back**: customers the assistant could not help (a very
  large order, a question it could not answer, someone who wants a person), with the
  reason. Tap one to dial; **Called, done** takes it off the list.
- **Menu**: mark items sold out for the day, change prices. Changes apply from the next call.
- **Recent calls** on the home screen: every call with what was said.

## Settings

| Section | What it holds |
|---|---|
| Business | Name, kind of business, opening hours, speaking style (Hinglish default), greeting, extra instructions |
| Orders | Pickup on/off, delivery on/off, where you deliver (free text), optional list of the only places delivered to, minimum and maximum order, most of one item, payment line, call-back line, whether orders are saved under the caller's number, whether the last 4 digits are read back |
| API keys | Anthropic and Sarvam keys (write-only: a saved key is never shown again) |
| POS sheet (optional) | Web app address and key of a Google Sheets POS |
| Models | Claude model (default `claude-haiku-5-5`), speech-to-text model (`saaras:v4`), voice model (`bulbul:v3`), voice name, man/woman wording, speech language |
| Calls | Seconds before answering, longest call, whether test orders are saved |
| Backup | Export setup, Import a setup file, Import config.properties |

**Delivery places.** "Where you deliver" is free text for the assistant ("within 3 km
of the market"). "Only these places" is an optional comma-separated list it enforces:
named areas ("Sector 14, Sector 15, Green Park") or the floors of one building
("Ground, 1-10, Basement 1"). A caller anywhere else is told so and offered pickup, and
the order is refused in code if they insist. With floors listed, the floor is read from
the caller's own words ("पाँचवें floor", "3rd floor", "basement").

**Copying a setup to another phone.** Settings, Backup, **Export setup** writes your
settings and menu to `autocall-setup.json` and opens the share sheet (Drive, mail,
WhatsApp). The file never contains a key or the POS address. On the other phone,
**Import a setup file**, then type the keys.

## How a call works

- Autocall answers, greets the caller (your greeting, or "Hello, {business}! बताइए, क्या
  order करना है?"), and listens.
- Asked "what do you have?", the assistant names the kinds of things on the menu, then
  the items and prices of the kind the caller picks.
- It takes the items and a name, asks pickup or delivery (only if you offer both) and
  where to deliver, reads the order back once with the total and the last four digits
  of the number it is saved under, and only after a clear yes saves it. Then it
  says how to pay, thanks the caller and ends the call.
- When it cannot help, it records a call-back request first, and only then tells the
  caller a staff member will call them (your call-back line). It cannot say that line
  unless the request is on record: the sentence is held back in code until it is.
- The caller can add to the order, change it, or cancel it in the same call, until
  staff mark it done.
- The in-call screen shows the live conversation, a **Take over** button (the assistant
  stops and staff talk on the earpiece) and **Hang up**. A second caller during a call
  gets the busy tone.

## What is enforced in code, whatever the caller or the model says

- **Nothing made up reaches the caller.** Every sentence is checked before it is spoken:
  each amount of money has to be a menu price or a total the pricing step gave, and the
  price has to be that item's own; an item named has to be on the menu; no offer,
  discount, free item or waiting time unless your own instructions say so. A sentence
  that fails is not spoken; the assistant is told what was wrong and answers again.
- An order is placed only if exactly those items were priced from the phone's menu
  first and the caller has replied since. Sold-out items cannot be ordered.
- More of one item, or a bigger total, than your limits is not taken on the phone; nor
  is an order below your minimum. Delivery only to the places you listed.
- A phone number is only ever spoken as its last four digits. A dictated number is
  counted digit by digit in code, and an order is refused if its number is not one the
  caller said.
- "Order placed" is said only after the order is saved.

When something fails:

- **No internet, no speech credit, keys missing, or an empty menu:** Autocall does not
  answer, so the phone rings for a person. The home screen says why.
- **Speech service or Claude failing mid-call:** the caller hears a stored apology and
  the call ends. Nobody is left in silence.
- **Silence, noise, or a very long call:** two "hello?" prompts, then a goodbye. Calls
  are capped at 5 minutes (Settings, Calls).
- **Outside opening hours:** callers are told when you are open, and no order is taken.
- **POS sheet unreachable:** nothing is lost; orders are saved on the phone first and
  copied to the POS in the background.

## How the assistant hears and speaks on a call

Android does not let ordinary apps put audio into a call. Autocall has two ways:

- **Loudspeaker (default without the helper).** The call runs on speakerphone: the
  microphone hears the caller and the caller hears the loudspeaker. On some phones the
  phone's echo cancelling removes the loudspeaker's sound from the call, so the caller
  hears nothing. By default the assistant therefore does not answer without the
  direct-line helper (`call.answerWithoutLine=false`); turn that on only for a phone
  whose loudspeaker callers can hear.
- **The direct line (recommended).** A small helper started over USB debugging lets the
  assistant hear the caller straight from the call and speak into the call itself. Room
  noise cannot get in, and the caller can talk over the assistant to interrupt it. No
  root needed:

  ```bash
  ./start-direct-audio.sh
  ```

  Run it with the phone on USB, again after every phone restart and app update, and
  keep USB debugging on. The home screen says which way calls are travelling.

Other notes:

- **Voice.** `bulbul:v3` with the voice `sunny` by default. Hindi verbs differ for a man
  and a woman ("कर रहा हूँ" / "कर रही हूँ"), so the assistant's wording follows the voice
  name, or the man/woman setting.
- **A voice, or a noise.** The speech service can turn a scraping chair into "हाँ", which
  at the wrong moment would confirm an order. Sound is checked for the pitch of a voice
  first, and a bare "हाँ" from doubtful sound is asked for again.
- **The phone becomes a dedicated line.** Autocall replaces the phone's normal call
  screen while it is the default phone app.

## Optional: a Google Sheets POS

`pos/phone.gs` and `pos/phone_panel.html` add a phone line to a Google Apps Script POS:
a webhook the app calls, a `Phone_Orders` sheet, a `Phone_Calls` log and a panel for the
POS screen. With it set up in Settings, POS sheet, the Menu screen gets **Import from
POS** (prices and items come from the sheet; the phone keeps its other names and
sold-out marks), and every order, cancellation, call-back request and call is also sent
to the sheet. Without it, nothing changes.

1. In the Apps Script editor add a script file `phone` with `pos/phone.gs`, and an HTML
   file `phone_panel` with `pos/phone_panel.html`. In `index.html`, just above
   `</body>`, add `<?!= include('phone_panel'); ?>`.
2. Run `setupPhoneLine` once; the execution log prints the POS key.
3. Deploy as a web app with access **Anyone**; copy the URL (it ends in `/exec`).
4. Enter the URL and key in the app (Settings, POS sheet).

`PHONE_CHECK_FLOORS` at the top of `phone.gs` adds a floor check on the POS side for a
business that delivers to the floors of one building; it is off by default.

## Building

The app is a normal Gradle Android project in `android/` (AGP 8.5, Kotlin 2.1, compile
SDK 34, JDK 17, Gradle 8.9). There is no Gradle wrapper in the repository; create one
once with `gradle wrapper --gradle-version 8.9` in `android/`, or use Gradle 8.9 directly:

```bash
cd android
gradle assembleDebug          # android/app/build/outputs/apk/debug/app-debug.apk
gradle testDebugUnitTest      # unit tests
```

Unit tests cover pricing, menu matching (other names, sold-out items, POS import),
delivery places, opening hours, speech detection, the checks on what the assistant may
say, the system prompt being built from the settings, orders kept on the phone, and
setup files never carrying a key. Scripted callers against the real Claude model
(`AgentScenarioTest`) run only when a key is passed in, and cost a little per run:

```bash
AUTOCALL_ANTHROPIC_KEY=... gradle testDebugUnitTest --tests '*AgentScenarioTest*'
```

### Releases (GitHub Actions)

`.github/workflows/android.yml` builds the debug and release APKs with Gradle 8.9 and
JDK 17 on every push and pull request, runs the unit tests, and uploads both APKs as
build artifacts. Pushing a tag such as `v1.0.0` also attaches them to a GitHub release.

Release signing uses two repository secrets, when they are set:

- `ANDROID_KEYSTORE_B64`: your release keystore, base64-encoded (`base64 -w0 release.jks`).
- `ANDROID_KEYSTORE_PASS`: its password (used for the key too).

The key alias defaults to `autocall`; set the secret `ANDROID_KEY_ALIAS` (and
`ANDROID_KEY_PASS` if the key's password differs) to change it. Without the secrets, the
release APK is signed with a debug key so it still installs, but it cannot be updated by
a properly signed build later. Never commit a keystore or a password.

## Files

- `android/` the app. Code in `android/app/src/main/java/com/autocall/phone/`:
  `Business.kt` (settings model, defaults, delivery places, fixed lines), `Prompt.kt`
  (the system prompt, built from the settings and the menu), `Menu.kt`, `Guard.kt`
  (checks on what may be said), `OrderAgent.kt` (Claude and its tools), `Store.kt`
  (menu, orders and call-backs on the phone), `Core.kt` (settings storage, setup files),
  `Screens.kt` and `Manage.kt` (screens), `AgentSession.kt`, `CallService.kt`,
  `Audio.kt`, `Net.kt` (Sarvam and the optional POS), `Bridge.kt` (direct-line helper).
- `pos/` the optional Google Sheets POS add-on.
- `config.example.properties` every setting, for setting a phone up from a computer.
- `setup-phone.sh`, `start-direct-audio.sh` USB helpers.
