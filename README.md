# OmniLink HT for the AnySecu W6 PRO

An experimental Android push-to-talk client for HamVoIP/AllStar IAX2 nodes, which also drives this radio's own UHF/DMR module. This branch is the version tested on the AnySecu W6 PRO. For other radios, see the [main page](https://github.com/ATVWES/OMNILINK_HT_POC).

## Download and install

Get `OmniLinkHT_1.7.25_AnySecu_W6PRO-debug.apk` (82 MB) from the [v1.7.25-anysecu release](https://github.com/ATVWES/OMNILINK_HT_POC/releases/tag/v1.7.25-anysecu).

1. Turn on USB debugging in Android's developer options, connect the radio with a data cable and allow the computer on the radio.
2. Install Android SDK Platform Tools and check that `adb devices` lists the radio.
3. Run `adb install -r OmniLinkHT_1.7.25_AnySecu_W6PRO-debug.apk`. Installing over 1.7.3 from this page keeps your accounts and channels. If Android refuses because the signing key differs, uninstalling the old copy first erases its settings.
4. Open OmniLink HT and allow the microphone.
5. For the GPS switch, once per radio: `adb shell pm grant com.omnilink.ht android.permission.WRITE_SECURE_SETTINGS`. Without it, the switch opens Android's location page.
6. Close the factory "Poc-DMR" app before using UHF mode. Both use the same module.

No accounts, channels, contacts, DMR ID or passwords are included. This is a debug-signed build, not a production release.

## What's new since 1.7.3

- **Repeat Mode now works on the AnySecu.** It passes audio both ways between an AllStar channel and an analog or DMR channel. Turn it on under **Settings → RF Settings → Repeat mode**. It transmits on UHF only while someone is really talking on the network, and stops at your transmit time limit. The radio's own speaker stays silent while it repeats. The volume setting on that page changes how loud UHF is on the network.
- **APRS messages.** Send and receive messages from the **Message** button on the main screen, with saved contacts, quick messages and replies. They go over WiFi or cell data, not UHF. Turn on **Receive messages** to get them.
- **Texts to phones.** A message to a 10-digit number goes through the APRS SMS gateway. The phone's owner has to sign up at [aprs.wiki](https://aprs.wiki/sms/) first.
- **Buttons wake the screen.** PTT, SOS, the channel knob and the volume keys turn the screen on. For the other buttons, turn on "OmniLink: any button wakes screen" in Android's accessibility settings; it is off until you do.
- **Faster menus and typing box,** a quieter PTT chirp, and PWR-H or PWR-L on the UHF screen.

APRS needs an amateur call sign and your own passcode. **Anyone can read APRS messages and positions, including the phone number a text goes to.**

Transmit only on frequencies you are licensed for. Check that your license and the channel allow linking to a network before using Repeat Mode.

## What has been tested

On one real W6 PRO with Android 10:

- Repeat Mode in both directions, on an analog channel and on a DMR simplex channel
- Signing in to APRS for messages, and the message screens
- AllStar connection

Not yet tried on this radio with 1.7.25: sending and receiving an APRS message, ordinary UHF and DMR calls without Repeat Mode (they worked on 1.6.0), the volume keys waking the screen, and a first install on a radio that never had OmniLink.

## Edit accounts and channels

1. Open **Settings → Accounts**, choose **Edit** beside ALLSTAR, GMRSHUB or FREEDOM NATION.
2. Enter your own external hostname/IP, IAX port, optional internal address and port, node number, callsign, IAX username and password. **Save & connect** uses your node's credentials. The example username `myphone-iax-rpt` and password `password` are placeholders, not secure defaults; replace them with the values configured on your node. No personal server address is included.
3. Open **CH** to select a channel; use **+ Add channel** or long-press a channel to edit it. ALLSTAR and GMRSHUB start with the supplied channel lists; FREEDOM NATION starts empty until you add its channels. These are node links, not analog/UHF frequencies.
4. In **Settings → Buttons & Bluetooth**, assign the PTT key if needed. Use **Audio & advanced**, mic source and mic gain settings to adjust the radio. Test PTT and receive audio with a suitable test node.

Fresh installations receive the three starter accounts and do not auto-connect until configured. Existing accounts and channels are preserved on an in-place upgrade. Credentials are stored in the app's local storage; do not commit exports or screenshots containing them.

## More features

- **UHF mode:** the account button also steps to the radio's own module, with up to 6 zones of 32 channels.
- **DMR:** set a channel's Type to "DMR digital" and enter its color code, time slot and talkgroup. Enter your own DMR ID under **RF Settings** before transmitting. Encryption is not supported. Saved DMR contacts show the name of who is talking.
- **Channel knob:** changes channels in AllStar and UHF mode.
- **GPS tracking:** sends the position to APRS, a private server, or both.

## Build and edit

1. Open the project in Android Studio or VS Code with JDK 17, Android SDK 34 and the Android build tools installed. Let Gradle download dependencies, including GeckoView from Mozilla's Maven repository.
2. Build with `gradlew.bat assembleDebug` on Windows or `./gradlew assembleDebug` on macOS/Linux. The APK is produced in `app/build/outputs/apk/debug/`.
3. The radio screen and starter channel lists are in `app/src/main/assets/olht/`; Kotlin device, PTT and audio integration are in `app/src/main/java/com/omnilink/ht/`. `UhfEngine.kt` picks the UHF driver: `Zl8668Uhf.kt` or `AnySecuUhf.kt`. Test changes on a backup device before deployment.

**Device-specific caution:** Mic and speaker integration uses vendor-specific routes and broadcasts. Behavior may vary by firmware, Bluetooth hardware and radio. The splash is an app screen, not a replacement for the protected system boot animation. No system changes are required to install the app.
