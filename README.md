# OmniLink HT — ZL8668

An experimental Android push-to-talk client for HamVoIP/AllStar IAX2 nodes, adapted for the KSUN ZL8668 / BQ889. The app uses GeckoView because the tested firmware has no usable system WebView. **The device has limited RAM and Android can stop the app under memory pressure.** Verify reliability on your radio before relying on it.

## Download and install

**KSUN ZL8668:** download [OmniLinkHT_ZL8668_gecko_v1.2.15-debug.apk](https://github.com/ATVWES/OMNILINK_HT_POC/releases/download/v1.2.15-zl8668/OmniLinkHT_ZL8668_gecko_v1.2.15-debug.apk) (82 MB), or pick it from the [v1.2.15 release page](https://github.com/ATVWES/OMNILINK_HT_POC/releases/tag/v1.2.15-zl8668).

**KSUN ZL10:** use the older [v1.1.0 release](https://github.com/ATVWES/OMNILINK_HT_POC/releases/tag/v1.1.0). The source on `main` is now for the ZL8668; the ZL10 source is kept under the `v1.1.0` tag.

1. Enable USB debugging in Android developer options and connect the radio with a data cable. Authorize the computer on the radio.
2. Install Android SDK Platform Tools and check that `adb devices` lists the radio.
3. Run `adb install -r OmniLinkHT_ZL8668_gecko_v1.2.15-debug.apk` from the directory containing the APK. In-place upgrades require an APK signed with the same key; do not uninstall an existing copy if you need to preserve its accounts and settings.
4. Open OmniLink HT and grant microphone permission. Keep the radio's PoC feature enabled. The app is separate from the vendor analog/UHF menu; do not flash firmware or remove vendor radio/telephony components.

This APK is debug-signed, not a production release. Builds made with a different signing key cannot update it in place. Test transmit, release and audio on your own radio before relying on it.

## In testing: 1.4.0 (no download yet)

This is on the `uhf-mode` branch and has not been released.

- **UHF mode:** the account button also steps to the radio's own UHF module: up to 6 zones of 32 channels. **Settings → RF Settings** has channels, power and Repeat Mode, which passes audio between a UHF channel and an AllStar channel. Repeat Mode has not been tested on the air; leave it off until you have checked it.
- **GPS tracking:** **Settings → GPS tracking** turns the radio's GPS on or off and sends its position to the APRS network (seen on aprs.fi), a private server, or both. SmartBeaconing, a fixed interval, and a position after every PTT release are supported. APRS needs an amateur call sign and your own passcode, and positions sent there are public. A GPS fix and a real APRS login have not been confirmed yet.
- **APRS icon** on the main screen: grey off, amber waiting for GPS, green sent, red a problem.

The GPS switch needs one permission per radio, granted over USB: `adb shell pm grant com.omnilink.ht android.permission.WRITE_SECURE_SETTINGS`. Without it, the switch opens Android's location page.

## What's new in 1.2.15

- Restyled main screen for the 128x160 display.
- Choosing a channel disconnects from the current one and connects to the new one right away.
- Channel names keep the same letter height; long names are narrowed to fit.
- The PTT chirp starts sooner after a press.
- Receive audio is restored when the vendor launcher mutes the speaker after a transmission.

## Edit accounts and channels

1. Open **Settings → Accounts**, choose **Edit** beside ALLSTAR, GMRSHUB or FREEDOM NATION.
2. Enter your own external hostname/IP, IAX port, optional internal address and port, node number, callsign, IAX username and password. **Save & connect** uses your node's credentials. The example username `myphone-iax-rpt` and password `password` are placeholders, not secure defaults; replace them with the values configured on your node. No personal server address is included.
3. Open **CH** to select a channel; use **+ Add channel** or long-press a channel to edit it. ALLSTAR and GMRSHUB start with the supplied channel lists; FREEDOM NATION starts empty until you add its channels. These are node links, not analog/UHF frequencies.
4. In **Settings → Buttons & Bluetooth**, assign the PTT key if needed. Use **Audio & advanced**, mic source and mic gain settings to adjust the radio. Test PTT and receive audio with a suitable test node.

Fresh installations receive the three starter accounts and do not auto-connect until configured. Existing accounts and channels are preserved on an in-place upgrade. Credentials are stored in the app's local storage; do not commit exports or screenshots containing them.

## Build and edit for ZL8668

1. Open the project in Android Studio or VS Code with JDK 17, Android SDK 34 and the Android build tools installed. Let Gradle download dependencies, including GeckoView from Mozilla's Maven repository.
2. Build with `gradlew.bat assembleDebug` on Windows or `./gradlew assembleDebug` on macOS/Linux. The APK is produced in `app/build/outputs/apk/debug/`.
3. The radio screen and starter channel lists are in `app/src/main/assets/olht/`; Kotlin device, PTT and audio integration are in `app/src/main/java/com/omnilink/ht/`. Test changes on a backup device before deployment.

**Device-specific caution:** Mic and speaker integration uses vendor-specific routes and broadcasts. Behavior may vary by firmware, Bluetooth hardware and radio. The splash is an app screen, not a replacement for the protected system boot animation. No system or UHF programming changes are required to install the app.
