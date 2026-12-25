# MuseDive for Android — Tofu Edition

[日本語](README.ja.md)

Talk to **Tofu** and let Muse use your Android tablet or phone. This fork keeps pairing, voice input, accessibility control, Instagram Reels scrolling, privacy app exclusions, Talk/Stop, and all `phone.*` commands unchanged, while adding:

1. **Tofu Avatar (built-in + importable)** — Replaces the pixel avatar with **Tofu**, a cute cheerful girl character in a normal outfit with animated idle blinking, breathing, listening halo, thinking dots, and talking mouth states. Keeps the exact same tap-to-talk, hold-to-hide, drag, edge-tuck/peek, and size behavior. You can also import your own image or ZIP sprite pack in **Details › Tofu avatar**.
2. **Natural Young Female Voice (built-in + importable)** — Uses a free, open-weight on-device neural voice (**Supertonic-2** via ONNX Runtime, female presets `F1`–`F3`, downloaded once on demand in **Details › Tofu voice**, 100% offline after download, no paid API and no secret keys). Automatically falls back to the best local female Android text-to-speech voice when offline or before download. **Note:** This is an open-weight Supertonic neural voice, **not** Muse's app voice. You can also import your own custom voice pack in **Details › Tofu voice**.
3. **Hands-Free Continuous Conversation Mode** — Toggle **Hands-free** on Home or in Details to talk to Tofu naturally in the background while using other apps (she replies by voice). Includes a pulsing green listening indicator on Tofu and in the notification, quick **Mute mic** / **Pause** / **Stop**, adaptive Voice Activity Detection (VAD) so silence and short background taps are not sent, and automatic mic shutoff when paused, muted, or while any excluded privacy app is on screen. Existing press-to-Talk mode continues to work the same way.

---

## Signing Key & Installing on Tab S11 (Important)

> **Different signing key:** This fork's debug APK uses a different signing key from upstream / GitHub Release APKs. If you already have MuseDive installed, **uninstall the previous version first**, install this APK fresh, and **pair with Muse again**.

### Download from GitHub Actions
1. Open this fork's **Actions** tab → **Build Tofu Debug APK** → open the latest green run.
2. Download the **`musedive-tofu-debug-apk`** artifact and unzip `app-debug.apk`.

### Install on Samsung Galaxy Tab S11
- **On the tablet directly:** Copy `app-debug.apk` to Downloads and tap it (allow *Install unknown apps* for My Files / Chrome when prompted).
- **Or via USB / ADB:** `adb install app-debug.apk` (after uninstalling any differently signed build).
- **Android 13+ Accessibility step:** After installing, open **Settings › Apps › MuseDive › ⋮ (top right) › Allow restricted settings**, then enable MuseDive in **Settings › Accessibility › Installed apps**.

---

## Importing Your Own Avatar (Details › Tofu avatar)

In **Details › Tofu avatar**, tap **Import image or ZIP**, preview Idle/Talking, or tap **Use Tofu** anytime to switch back. Your choice persists across restarts.

- **Single image (`.png`, `.jpg`, `.webp`)**: Automatically cropped/fitted into the avatar frame with gentle breathing bob and talking-bounce animation.
- **Animated sprite pack (`.zip`)**: Put PNG/JPG/WebP frames in a `.zip` (max 16 MB, 40 files). Either name files by state (`idle.png`, `blink.png`, `talk_1.png`, `talk_2.png`, `listen.png`, `think.png`, `sleep.png`, `error.png`) **or** include an `avatar.json` manifest:

```json
{
  "name": "My Tofu",
  "fps": 8,
  "idle": ["idle_1.png", "idle_2.png"],
  "blink": ["blink.png"],
  "talk": ["talk_1.png", "talk_2.png", "talk_3.png"],
  "listen": ["listen.png"],
  "think": ["think.png"],
  "off": ["sleep.png"],
  "error": ["error.png"]
}
```

---

## Importing Your Own Voice (Details › Tofu voice)

There is no downloadable Muse voice file, and this repository ships **no voice samples, no third-party voice models, and no API keys**. In **Details › Tofu voice**, tap **Import voice pack**, adjust **Speed** and **Pitch**, tap **Test voice**, or tap **Reset to built-in** anytime. Your selection persists across restarts.

Three free, on-device formats are supported:

1. **Piper / VITS ONNX Voice Pack (`.zip`, recommended for custom trained voices)**
   - Fine-tune a Piper VITS model for free on Google Colab using ~10–30 minutes of clean 22.05 kHz WAV reference audio clips + transcripts, then export `model.onnx` and `model.onnx.json`.
   - Zip `model.onnx`, `model.onnx.json`, and an optional `voice.json` (`{"name": "My Tofu Voice", "speed": 1.0, "pitch": 1.0}`) and import the `.zip` in Details. Runs 100% offline on the tablet via ONNX Runtime.
2. **Supertonic Voice Style (`.json` or `.zip`)**
   - Import a Supertonic style JSON containing `style_ttl` and `style_dp` tensors (either a standalone `.json` using the downloaded Supertonic-2 engine, or a `.zip` containing `style.json` + optional custom Supertonic ONNX files and `voice.json`).
3. **Reference-Audio WAV Pack (`.zip` or single `.wav`)**
   - Zip clean 16-bit PCM reference sample(s) (`reference.wav` or `samples/*.wav`), optional exact phrase replies (`phrases/hi_jeffrey.wav`), and an optional `voice.json`:
   ```json
   {
     "name": "Tofu Reference",
     "pitch": 1.08,
     "speed": 1.05,
     "phrases": {
       "hi jeffrey": "phrases/hi_jeffrey.wav"
     }
   }
   ```
   - On import, MuseDive measures the reference audio's fundamental pitch (F0) to calibrate the built-in on-device neural voice automatically and plays any matching phrase clips directly.

---

## Continuous Hands-Free Mode & “hey Tofu” Wake Phrase — Limits

- **“hey Tofu” wake phrase (on by default in continuous mode):** When **Hands-free** and **Wake phrase (“hey Tofu”)** are on, Tofu waits in sky-blue standby (**Say “hey Tofu” to talk…**). Once she hears **“hey Tofu”**, she chimes and switches to active green listening (**Hands-free listening…**) so you can keep talking turn after turn **without repeating “hey Tofu”** every message. After **45 seconds of quiet**, or if you **Mute**, **Pause**, **Stop**, or open an excluded app, she quietly returns to standby. Turn **Wake phrase** off in **Details › Connection** for direct VAD listening, or adjust **Wake sensitivity** (**Low** / **Medium** / **High**).
- **Barge-in (cut Tofu off while she is speaking):** In hands-free mode, MuseDive keeps listening during Tofu's spoken reply using Android's `VOICE_COMMUNICATION` echo-canceled input (`AcousticEchoCanceler` + `NoiseSuppressor`) and a stricter barge-in threshold so her own voice does not self-trigger. As soon as you speak over her, she stops TTS immediately, discards the rest of that reply, and sends what you just said without making you repeat it. You can also tap **Tofu** or **Interrupt / Stop** while she is speaking to cut her voice off instantly and go right back to listening. *(Honest limit: at maximum tablet speaker volume, hardware AEC quality varies by room acoustics and may occasionally need a slightly firmer voice or a tap to cut in.)*
- **Silent tablet-control commands:** Normal successful tablet-control requests (like scrolling Reels, tapping, opening apps, or going home) execute silently with only a short on-screen status update and no spoken confirmation. Tofu still speaks whenever a command fails or is blocked, needs your choice/approval, or you asked a question.
- **Avoiding self-wake & Reel/background audio:** Listening stops completely while Tofu is speaking (plus a 700 ms post-speech cooldown) and filters echoes of her own last reply. While media/Reels audio is playing (`AudioManager`), wake matching tightens automatically and ignores long video-narration sentences. **Honest limits:** Wake detection uses Android's free on-device `SpeechRecognizer` (no paid API, no secret keys). Because `SpeechRecognizer` runs in short cycles, there can be a brief ~0.35 s restart gap between cycles, some ROMs may play a soft system listen chime, and loud foreground Reel audio that literally says “hey tofu” clearly can still occasionally trigger it (use **Low** sensitivity when watching Reels). If a device has no speech recognition service installed, continuous mode falls back to direct VAD.
- **Foreground service:** Uses Android's `FOREGROUND_SERVICE_MICROPHONE` (`specialUse|microphone`) on `MuseLinkService` with a persistent status notification showing **Say “hey Tofu” to talk…**, **Hands-free listening…**, **Hands-free muted**, or **Mic paused (excluded app)**.
- **Android 14+ background-mic rule:** Android only allows a foreground service to start using the microphone from a visible app screen or user-initiated trigger. Toggle **Hands-free** on from Home or Details (or tap the floating Tofu avatar once after a reboot) so the service acquires microphone access cleanly.
- **Battery use:** Continuous listening and wake-phrase standby keep the microphone and on-device speech/VAD running while enabled, which noticeably increases battery drain compared to press-to-Talk. Mute or turn off **Hands-free** when you don't need it, and set Battery to **Unrestricted** in Android App info so Samsung One UI doesn't kill the service mid-session.
- **Privacy:** The microphone is immediately stopped and released whenever MuseDive is **Paused**, **Muted**, or while any app checked under **Details › Blocked apps** is on screen.

---

## Original MuseDive Overview & Build from source

This independent community project requires your own Muse. No ESP32 board is needed. Our tested same-phone setup uses a Mac and USB once. See [Pair with Muse](#pair-with-muse). The app is under development. Check the active screen before asking Muse to perform sensitive actions.

**Privacy.** When requested, screen content, screenshots and voice input can be sent to your Muse on Meta's servers. The latest uploaded screen image stays in your Muse until replaced. Exclude sensitive apps in Details. Pause in the notification or disable MuseDive in Android accessibility settings to stop control. Keep pairing files and SDK tokens private.

Requirements: JDK 17 or newer (`JAVA_HOME` set, or `java` on `PATH`), Android SDK with platform android-36 (`local.properties` with `sdk.dir=…`, or `ANDROID_HOME`). NDK is optional (Tofu's built-in avatar renders in pure Kotlin/Canvas).

```sh
./gradlew test assembleDebug
```

The APK is `app/build/outputs/apk/debug/app-debug.apk`. The wrapper downloads its pinned Gradle version; dependency versions are pinned in `gradle/libs.versions.toml`.

## Set up (in the app)

1. **Welcome**.
2. **What MuseDive reads, and why**: read it and tap **Agree** (nothing is turned on before this).
3. **Accessibility**: turn on MuseDive in Settings › Accessibility.
4. **Microphone** and 5. **Notifications**: allow both.
6. **Keep running in the background**: choose "Don't optimise" / "Unrestricted" for MuseDive.
7. **Pair with Muse** (next section).
8. **Your Muse avatar**. Tap Muse to talk or hold to hide without disconnecting. Drag to either side to
   leave just the face visible. Tap the face to restore it. The **MUSE** Quick Settings tile and the home
   screen switch show or hide Muse without starting the microphone. You can also talk using the notification,
   the optional accessibility shortcut or the digital assistant.
9. **Start**: the link starts and stays on, with a notification showing its state, **Talk**, **Pause** and
   **Quit** (and **Stop** while Muse is working).

Press the talk button, speak, and Muse acts on the phone; the screen you are on stays as it is. When Muse finishes
you get "Muse" with its last answer, or "Done ✓". **Details** shows each setup item, the pairing, the last
commands (name, result and how long each took; never screen text) and the list of apps MuseDive must never read or touch.

New voice requests share one dedicated Muse side chat on this installation. Restarting the app or reconnecting keeps the same chat. Clearing app data or reinstalling starts a new one. Existing main chat messages stay where they are.

**PayPay** — When MuseDive detects a PayPay window, it turns off its own accessibility service and stops the link. If PayPay still shows a restriction, reopen it. After payment, tap the notification or go to Settings → Accessibility → MuseDive to turn it back on.

## Pair with Muse

### Muse Pair QR (0.1.2+)

1. Choose Mac or Windows in MuseDive. On your computer open Muse Pair for [Mac](https://museearth.ai/download/muse-pair) or [Windows](https://museearth.ai/download/muse-pair-windows) with Bluetooth enabled.
2. Enter your [SDK token](https://gadgets.muse.ai/settings/sdk-tokens) in Muse Pair. In Muse → Settings → Devices, add the device shown by Muse Pair.
3. Scan the private code in MuseDive with Google Play services. Never share or capture it. Android hardware verification is pending.

For the following methods choose **USB, Bluetooth or pairing file**.

**Muse on this phone.** Connect the phone to a trusted Mac by USB for the first setup. Follow the [Mac relay instructions](mac-relay/README.md) to register through Muse on this phone without transferring a pairing file.

### No Mac? Ask Muse about your setup (advanced)

One user reported pairing without a Mac after giving Muse SSH and Android Debug Bridge (ADB) access. We have not reproduced this. The host, connection method and commands are unknown. This is not a built-in pairing mode or a confirmed phone-only setup.

Start by asking Muse **without granting access**:

> Can you help me pair MuseDive on Android without a Mac? First explain what devices and permissions you need, what each command does, and how to revoke access. Wait for my approval before making changes.

SSH and ADB can give broad control over a computer and phone. Only use devices you control. Review each step, keep debugging off the public internet and never paste private keys, SDK tokens or pairing files into chat. Verify the linked Muse in MuseDive. Even if setup fails, revoke temporary SSH access, remove ADB authorizations and turn off any debugging you enabled.

### Pairing file

The pairing script lives in MuseDive for iPhone's repository,
[github.com/notef-neighbor/musedive-iphone](https://github.com/notef-neighbor/musedive-iphone). It needs a Mac
with Bluetooth and `swiftc` (Xcode or the Xcode Command Line Tools: `xcode-select --install`). In a clone of that
repository:

```sh
git clone https://github.com/notef-neighbor/musedive-iphone.git && cd musedive-iphone
bash Scripts/muse-pair.sh --token-file /path/to/sdk-token --out ~/muse-pairing-android.json
```

Add the gadget in the Muse app when the script asks, then copy the file to the phone (for example
`adb push ~/muse-pairing-android.json /sdcard/Download/`) and choose it in **Pair with Muse › Choose pairing file**.
MuseDive checks it with Muse, keeps it encrypted with the Android Keystore and offers to delete the copy. Use a
new file for this phone: reusing the iPhone's file makes the two phones keep pushing each other off Muse. Never
commit or share the file; it holds Muse tokens.

**Bluetooth (built, untested).** When the Muse app runs on another phone or tablet: paste your Muse SDK token,
tap **Start Bluetooth pairing**, then add a gadget in the Muse app on the other device.

## Tests

```sh
./gradlew test                       # protocol, commands, plans and cues on the JVM
ANDROID_SERIAL=emulator-5554 ./gradlew :app:connectedDebugAndroidTest   # on an emulator (android-35 image)
```

The instrumented tests turn on the accessibility service themselves and drive a debug-only test screen: reading
texts and bounds, password fields, taps, typing Japanese and emoji, Enter, swipes, keys, screenshots, plans,
opening apps and Home. Run them on an emulator, not on your own phone (they change accessibility settings).

## Layout

See [docs/STRUCTURE.md](docs/STRUCTURE.md).

## License

Apache License 2.0 ([LICENSE](LICENSE)). Parts are translated from Meta's Muse Gadget SDK; see [NOTICE](NOTICE)
and [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
