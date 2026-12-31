# OmniLink HT

An experimental Android push-to-talk client for HamVoIP/AllStar IAX2 nodes, made for PoC handheld radios. It also drives the built-in UHF module of the KSUN ZL8668 and the UHF/DMR module of the AnySecu W6 PRO. The app brings its own browser engine (GeckoView) because these radios have no usable system WebView. **Small radios have little RAM and Android can stop the app under memory pressure.** Verify reliability on your radio before relying on it.

## Download and install

**One download for every radio:** [OmniLinkHT_gecko_v1.7.3_nonRF_UHF_DMR_GPS-debug.apk](https://github.com/ATVWES/OMNILINK_HT_POC/releases/download/v1.7.3/OmniLinkHT_gecko_v1.7.3_nonRF_UHF_DMR_GPS-debug.apk) (82 MB), or pick it from the [v1.7.3 release page](https://github.com/ATVWES/OMNILINK_HT_POC/releases/tag/v1.7.3). The app checks the radio's hardware when it starts and hides UHF and DMR where the radio doesn't have them.

| Your radio | What you get |
| --- | --- |
| nonRF_noGPS: no supported UHF module, no GPS | AllStar. Leave GPS tracking off. |
| nonRF_GPS: no supported UHF module, with GPS | AllStar, GPS tracking and APRS |
| UHFonly_GPS: KSUN ZL8668 / BQ889 | AllStar, GPS and APRS, analog UHF, Repeat Mode |
| DMR_GPS: AnySecu W6 PRO | AllStar, GPS and APRS, analog UHF, DMR, channel knob |

Needs Android 5.1 or newer on a 32-bit ARM compatible radio.

**Tested on:** 1.7.3 on an AnySecu W6 PRO (Android 10). On the ZL8668 the newest version tried is 1.4.0; its UHF driver has only been reorganised since, but 1.7.3 itself has not been run there. [1.2.15](https://github.com/ATVWES/OMNILINK_HT_POC/releases/tag/v1.2.15-zl8668) stays available for it. **KSUN ZL10:** use the older [v1.1.0 release](https://github.com/ATVWES/OMNILINK_HT_POC/releases/tag/v1.1.0), whose source is under the `v1.1.0` tag.

1. Enable USB debugging in Android developer options and connect the radio with a data cable. Authorize the computer on the radio.
2. Install Android SDK Platform Tools and check that `adb devices` lists the radio.
3. Run `adb install -r OmniLinkHT_gecko_v1.7.3_nonRF_UHF_DMR_GPS-debug.apk` from the directory containing the APK. In-place upgrades require an APK signed with the same key; do not uninstall an existing copy if you need to preserve its accounts and settings.
4. Open OmniLink HT and grant microphone permission. Do not flash firmware or remove vendor radio/telephony components.
5. For the GPS switch, once per radio: `adb shell pm grant com.omnilink.ht android.permission.WRITE_SECURE_SETTINGS`. Without it, the switch opens Android's location page.

This APK is debug-signed, not a production release. Builds made with a different signing key cannot update it in place. Test transmit, release and audio on your own radio before relying on it.

## What's new in 1.7.3 (since 1.2.15)

- **UHF mode:** the account button also steps to the radio's own UHF module: up to 6 zones of 32 channels. **Settings → RF Settings** has channels, power and Repeat Mode, which passes audio between a UHF channel and an AllStar channel. Repeat Mode has not been tested on the air and is not available on the AnySecu.
- **DMR (AnySecu W6 PRO):** set a channel's Type to "DMR digital" and enter its color code, time slot and talkgroup. Enter your own DMR ID under RF Settings before transmitting. Encryption is not supported.
- **DMR contacts:** save names by DMR ID, and the status line shows who is talking.
- **Channel knob (AnySecu W6 PRO):** changes channels in AllStar and UHF mode.
- **AllStar status line:** shows your own ID while you transmit, and a node's name when that node says it is keyed. People connected over IAX still show as RECEIVE.
- **GPS tracking and APRS:** **Settings → GPS tracking** turns the radio's GPS on or off and sends its position to the APRS network (seen on aprs.fi), a private server, or both. SmartBeaconing, a fixed interval, and a position after every PTT release are supported. APRS needs an amateur call sign and your own passcode, and positions sent there are public.
- **APRS icon** on the main screen: grey off, amber waiting for GPS, green sent, red a problem. UHF mode shows the call sign from the APRS page.

On the AnySecu, close the factory "Poc-DMR" app before using UHF mode; both use the same module. Transmit only on frequencies you are licensed for. No channels, contacts or DMR ID are included.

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

## Build and edit

1. Open the project in Android Studio or VS Code with JDK 17, Android SDK 34 and the Android build tools installed. Let Gradle download dependencies, including GeckoView from Mozilla's Maven repository.
2. Build with `gradlew.bat assembleDebug` on Windows or `./gradlew assembleDebug` on macOS/Linux. The APK is produced in `app/build/outputs/apk/debug/`.
3. The radio screen and starter channel lists are in `app/src/main/assets/olht/`; Kotlin device, PTT and audio integration are in `app/src/main/java/com/omnilink/ht/`. `UhfEngine.kt` picks the UHF driver: `Zl8668Uhf.kt` or `AnySecuUhf.kt`. Test changes on a backup device before deployment.

**Device-specific caution:** Mic and speaker integration uses vendor-specific routes and broadcasts. Behavior may vary by firmware, Bluetooth hardware and radio. The splash is an app screen, not a replacement for the protected system boot animation. No system changes are required to install the app.
