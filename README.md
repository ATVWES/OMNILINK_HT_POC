# OmniLink HT — install guide for the KSUN PoC radio

OmniLink HT turns a KSUN Android PoC handheld into a dedicated **HamVoIP / AllStar** radio. The app calls your node directly over **IAX2** (the same method DVSwitch Mobile and IAXRpt use), with no OmniLink server in between. The radio's own PTT and keys drive it.

This guide covers:
- Installing the APK from a Mac or PC.
- Removing Zello.
- Making OmniLink HT start at boot and keep an icon on the home screen.
- First-time setup.

### Download

**[⬇ Download OmniLinkHT-debug.apk (v1.1.0, for the KSUN ZL10)](https://github.com/ATVWES/OMNILINK_HT_POC/raw/main/releases/OmniLinkHT-debug.apk)**. It is also attached to the latest [GitHub release](https://github.com/ATVWES/OMNILINK_HT_POC/releases/latest). Install it with `adb install -r OmniLinkHT-debug.apk` (section 3). `-r` keeps your saved accounts and channels.

### Radio this was tested on

| Item | Value |
|---|---|
| Sold as | KSUN ZL10 4G LTE PoC Walkie Talkie (Zello compatible) |
| Reports itself as (ADB) | model `ZX`, device `L809`, serial `5bedfced` |
| Android | 5.1.1 (API 22). The app also supports Android 5.1–8.1 units such as the ZL8868 and ZL10. |
| Screen | 160 × 128, landscape, 90 dpi |
| Built-in browser engine | Android System WebView 49 |
| Home screen | Launcher3 (`com.android.launcher3`) |
| Factory PoC app | Zello 5.7.0 (`com.loudtalks`), a privileged system app that auto-starts at boot |
| PTT key | `KEYCODE_DTT_PTT` (261), scan code 216 |
| Cellular (LTE) | FDD B1/B3/B5, TDD B38/B39/B40/B41. In the US only **B5 (AT&T 850 MHz)** applies, so a US SIM (e.g. Simbase, APN `simbase`) only works where AT&T band 5 is in range. Otherwise use Wi-Fi or a phone hotspot. |

---

## 1. What you need

- A Mac, Windows PC, or Linux PC with a USB data cable. Some charge-only Type-C cables will not work.
- **Android platform-tools (ADB).**
  - **Mac:** `brew install --cask android-platform-tools`, or use `~/Library/Android/sdk/platform-tools/adb` if the Android SDK is installed.
  - **Windows:** download *SDK Platform-Tools* from developer.android.com and unzip it, for example to `C:\platform-tools`.
- **The APK:** the prebuilt [`releases/OmniLinkHT-debug.apk`](releases/OmniLinkHT-debug.apk), or build it yourself (see [Building from source](#9-building-from-source)).
- Your **HamVoIP node details**:
  - IP address or hostname
  - IAX port (this station uses **4570**)
  - Node number
  - IAX username and secret
  - Callsign

Below, `adb` means the full path if it is not on your PATH, for example `~/Library/Android/sdk/platform-tools/adb`.

## 2. Turn on USB debugging on the radio

1. On the radio, open **Settings → About phone**.
2. Press **Build number** 7 times until it says *You are now a developer*.
3. Go back to **Settings → Developer options** and turn on **USB debugging**.
4. Plug the radio into the computer. When **Allow USB debugging?** appears, check **Always allow from this computer** and press **OK**.
5. Confirm the computer sees the radio:
   ```sh
   adb devices -l
   ```
   You should see a line like `5bedfced  device ... model:ZX device:L809`.
   - **`unauthorized`:** accept the prompt on the radio. If no prompt appears, unplug and replug the cable.
   - **Nothing listed:** try another cable or USB port.
   - **Two `adb` programs on one machine** (for example Homebrew plus the SDK) keep restarting each other's server. Use only one of them.

> With more than one Android device connected, add `-s 5bedfced` to every command. On macOS or Linux you can run `export ANDROID_SERIAL=5bedfced` once instead.

## 3. Install the app

```sh
adb install -r OmniLinkHT-debug.apk
```
The output should end with `Success`. `-r` lets you reinstall over an older version without losing your saved accounts and nodes.

### Microphone permission
- **Android 5.x:** granted automatically at install.
- **Android 6–8.1:** grant it ahead of time:
  ```sh
  adb shell pm grant com.omnilink.ht android.permission.RECORD_AUDIO
  ```

Start the app once:
```sh
adb shell am start -n com.omnilink.ht/.MainActivity
```
The first launch also puts the **OmniLink HT** icon on the home screen (see section 5).

## 4. Remove Zello

On this firmware Zello is a privileged system app in `/system/priv-app`. It starts at boot and takes over the screen and the PTT key. The ROM blocks `pm disable-user` from ADB (*Permission Denial*), so remove it for the radio's user account instead:

```sh
adb shell am force-stop com.loudtalks
adb shell pm uninstall --user 0 com.loudtalks
```
`Success` means Zello and its data are gone for this user. It no longer shows on the home screen, starts at boot, or listens to the PTT key.

Check that it's gone; this should print nothing:
```sh
adb shell pm list packages | grep loudtalks
```

- **If you later want Zello back:**
  - **Android 8.x radios:** run `adb shell cmd package install-existing com.loudtalks`.
  - **Android 5.1 units:** a **factory reset** is the only way to restore it.
- **Other PoC apps** (for example `com.zed3.sipua`) can be found with `adb shell pm list packages | grep -iE "ptt|poc|zed3|loudtalks"` and removed the same way.

## 5. Keep the OmniLink HT icon on the home screen

- **On its own:** the first launch adds a home-screen shortcut. On Android 5–7 this happens silently on Launcher3; on Android 8+ the radio asks first.
- **By hand:** if the icon is missing, open the **app drawer** (the grid icon), find **OmniLink HT**, then **long-press** it and drag it onto the home screen.
- **Check it:** take a screenshot of the home screen:
  ```sh
  adb shell input keyevent KEYCODE_HOME
  adb exec-out screencap -p > home.png
  ```

### Start at boot
OmniLink HT opens on its own when the radio boots, so you don't need the icon day to day. It also comes back to the front 12 s and 30 s after boot, in case another bundled app opens over it.

To test:
```sh
adb reboot
# wait about 60 s, then:
adb shell dumpsys activity activities | grep mFocusedActivity
```
The output should show `com.omnilink.ht/.MainActivity`.

## 6. First-time setup on the radio

### Controls

| Control | What it does |
|---|---|
| **⚙ (bottom-right)** | Opens Settings |
| **Account button (top-right)** | Switches to the next account. The badge shows which account is active. |
| **D-pad Left / Right** | On the channel line (`◀ TITLE ▶`): steps through the account's channels. Elsewhere: moves the highlight through **CH**, **CONNECT**, ⚙ and the account button. |
| **D-pad Up / Down** | Jumps between rows: account button (top), channel line, **CH** button, **CONNECT** / ⚙ (bottom) |
| **Select / OK** | Activates the highlighted item (cyan ring). On the channel line it links the shown channel, or unlinks it if it is already linked. |
| **In Settings and the account editor** | Up / Down move the cyan highlight. Select presses a button, ticks a box, or opens the keyboard on a field. The keyboard's ↵ (or Up / Down) finishes the field. Left / Right change a dropdown. **Back** (or a mapped Red) closes the keyboard, then steps back. |
| **PTT** | Talk, once it is mapped (step 3 below) |
| **Device volume keys** | Listening volume |

### Steps
1. **Add your account:** **Settings → Accounts → + Add account**, then fill in:

   | Field | This station |
   |---|---|
   | External IP | Your node's public address or DNS name. Tried first. |
   | Port | `4570` |
   | Internal IP | Your node's LAN address, for example `192.168.1.1`. Tried if the external address doesn't answer. Its port defaults to the external port. |
   | Node number | Your node, for example `1999` |
   | IAX username / password | The user and secret from the node's `iax.conf` |
   | Callsign | `KJ5SNL` (shown in the stencil header) |
   | Receive volume | `0`. Use −2 … +2 (5 dB per step) to even out accounts, for example a loud AllStar hub vs. a quieter GMRS hub. Left / Right changes it. |
   | PTT signaling | **Radio key / unkey** (DVSwitch Mobile / IAXRpt style) |

   Then **Save & connect**. The status line turns green: `Connected · 1999`. Below the level meter, the account name shows on the left and the node's user count on the right (for example `120 online`). You only need one of the two addresses.

2. **Channels:** each account has its own channel list (AllStar node number + title), so switching accounts switches channels.
   - The channel line shows the channel's title between ◀ ▶ arrows: green when linked, cyan when not, red while transmitting.
   - Step with the arrows (or Left / Right while the line is highlighted). Rest on a channel for 1.5 seconds while connected and it links, dropping any other link, so there is only one link at a time.
   - Select on the line links the shown channel right away; select the linked channel again to unlink it.
   - The **CH 3/15** button opens the full list. Select a channel to link it. **+ Add channel** asks for the AllStar node number and a title.
   - Hold Select (or long-press) on a channel for **Edit channel / Delete**. Delete asks again, with **Cancel** highlighted.
   - Accounts saved before channels existed start with the old shared node list.

3. **Map the PTT key:** **Settings → Buttons & Bluetooth → PTT → Assign**, then press the radio's PTT. The same screen maps:
   - Up / Down: switch account
   - Left / Right: previous / next channel (or move the highlight)
   - Green: select
   - Red: unlink / disconnect

   Bluetooth speaker-mic buttons work the same way. To send RX/TX audio over Bluetooth, turn on **Use Bluetooth headset / speaker-mic for audio**.

4. **Floating PTT:** an on-screen PTT button, **off by default** on this radio. Turn it on in **Settings → Floating PTT** for touch-only devices.

5. **Audio & advanced** (native screen):
   - Loudspeaker / communication audio
   - Keep-alive with the screen off
   - A live log of raw key codes
   - Extra OEM PTT broadcast intents

## 7. HamVoIP node requirements

- **IAX client login:** an IAX client user in the node's `iax.conf` with `auth=md5` and `allow=ulaw`, in a context that runs `rpt(<node>|X)`. This is the same login DVSwitch Mobile / IAXRpt use. A typical HamVoIP stanza:
  ```ini
  [myphone-iaxrpt]
  type=friend
  context=iaxrpt
  auth=md5
  secret=password
  host=dynamic
  disallow=all
  allow=ulaw
  transfer=no
  ```
- **Call tokens:** the app supports IAX call tokens, so `requirecalltoken=yes` on the node is fine.
- **Away from home:** forward **UDP 4570** (your IAX port) on the router to the node.
- **Home Wi-Fi:** on some home Wi-Fi networks (for example behind a Wi-Fi extender) the radio **cannot reach the node's public IP**, because that network won't loop back to the home's own public address. Put the node's LAN address (for example `192.168.1.1`) in the account's **Internal** field. The app tries the external address first and switches to the internal one after about 6 seconds with no answer. Auto-reconnects follow the same order.
- **Node directory:** the app downloads the public AllStarLink node list (`allmondb.allstarlink.org`) about once a week and keeps it on the radio. This is the only connection the app makes other than to your node.

## 8. Troubleshooting

| Symptom | What to check |
|---|---|
| `No answer from <ip>:<port>` | Wrong port (this node uses **4570**, not 4569). On home Wi-Fi, fill in the account's **Internal** address. Make sure UDP is forwarded on the router. |
| `Rejected: ...` | IAX username or secret doesn't match `iax.conf`, or the user's context is wrong. |
| PTT does nothing | Map it under **Settings → Buttons & Bluetooth**. Make sure Zello is removed (section 4). |
| No receive audio | Raise the volume with the device volume keys. Check **Audio & advanced → Loudspeaker**. |
| App not in front after boot | Check that Zello is removed. Reboot and check `mFocusedActivity` (section 5). |

Useful commands:
```sh
adb logcat -s OmniLinkHT                                     # app log: IAX frames, key presses, errors
adb shell getevent -lt                                       # raw hardware key events (Ctrl+C to stop)
adb exec-out screencap -p > screen.png                       # screenshot of the radio
adb shell am force-stop com.omnilink.ht                      # restart the app...
adb shell am start -n com.omnilink.ht/.MainActivity          # ...and open it again
adb shell am broadcast -a com.android.ptt.key.down           # simulate an OEM PTT press
adb shell am broadcast -a com.android.ptt.key.up
```

To uninstall OmniLink HT:
```sh
adb uninstall com.omnilink.ht
```

## 9. Building from source

You need **JDK 17 or newer** and the **Android SDK** (platform 34, build-tools 34.0.0). Create `local.properties` with `sdk.dir=/path/to/Android/sdk`, then build:

```sh
./gradlew assembleDebug                     # macOS / Linux
.\gradlew.bat assembleDebug                 # Windows PowerShell
```
The APK is written to `app/build/outputs/apk/debug/app-debug.apk`. Install it with `adb install -r` (section 3).

> **macOS note:** if the project lives on an iCloud-synced Desktop, iCloud may offload the built APK, leaving a `.app-debug.apk.icloud` placeholder. Copy the APK somewhere else (for example `/tmp`) right after building, or move the project out of iCloud.

### Project layout

| Path | Purpose |
|---|---|
| `app/src/main/assets/index.html` | Radio screen UI. Bundled, and written to run on the radio's old WebView 49. |
| `app/src/main/assets/fonts/` | Black Ops One stencil font (SIL OFL, see `OFL.txt`) |
| `IaxClient.kt`, `G711.kt` | IAX2 client: MD5 auth, call tokens, ulaw audio, key/unkey, DTMF |
| `RadioEngine.kt` | Link control, RX playback, mic TX, levels, auto-reconnect |
| `HardwareButtonBridge.kt` | Radio keys and OEM PTT intents passed to the UI |
| `NodeDirectory.kt` | AllStarLink node descriptions, cached on the device |
| `BootReceiver.kt` | Starts the app at boot |
| `RadioKeepAliveService.kt` | Keeps the CPU and Wi-Fi awake while the screen is off |
