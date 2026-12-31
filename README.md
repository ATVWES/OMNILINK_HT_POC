# OmniLink HT for the KSUN ZL60

A light version of OmniLink HT made only for the **KSUN ZL60** PoC radio, and a Windows app that installs it and edits its settings over USB. The versions for other radios are on the [main branch](https://github.com/ATVWES/OMNILINK_HT_POC).

The ZL60 has about 400 MB of memory, and the normal OmniLink was closed by Android for lack of it. This version uses plain Android screens and does three things: **AllStar over IAX2, PTT, and APRS/GPS**. It has no UHF or DMR, because the ZL60 has no two-way radio module.

> **Early test version, 1.7.5-lite5. Read "What has been tested" before you use it.** No accounts, addresses, call signs or passwords are included. You enter your own.

## Install with the Windows app

1. Open **OmniLink ZL60 Setup.exe** on Windows 10 or 11. The app isn't signed, so Windows may warn about an unknown publisher.
2. Turn the radio on and connect it with a USB **data** cable. USB debugging must be on. The bar at the top changes to **Radio connected**.
3. Press **Install OmniLink**. The app turns off the maker's install lock, installs OmniLink and makes it the home screen. If you leave the box ticked, it also turns off Zello and the built-in apps OmniLink doesn't need.
4. Fill in **AllStar accounts**, **Channels**, **WiFi** and **APRS and GPS**, then press **Send to radio**. WiFi has its own **Join network** button.

Passwords go to the radio only. The PC app doesn't save them. OmniLink keeps them in its own storage on the radio, unencrypted, so treat the radio as you would the password. New accounts made on the PC start without channels.

If the radio has an OmniLink signed with a different key, Android can't update it. The app warns you before it erases the old one, because its accounts are lost.

## Buttons

| Button | In OmniLink |
| --- | --- |
| Up / Down | Next / previous channel, or up / down a line in menus |
| PTT | Talk |
| Green | Connect, link or unlink the shown channel, or open the highlighted line |
| Center menu | Open or close settings |
| Red | Back. From the main screen it goes to the app menu |
| Knob | Volume |

## Turn Zello and the other apps back on

Nothing is deleted. In the Windows app, open **Built-in apps**, tick what you want back and press **Send to radio**. Without the app, with [adb](https://developer.android.com/tools/releases/platform-tools):

```
adb shell pm enable com.loudtalks
adb shell cmd package set-home-activity com.elink.simplelock/.MainActivity
```

The first line turns Zello on, the second brings back the maker's home screen. The other names are:

| App | Name for `pm enable` |
| --- | --- |
| Voice prompts, text-to-speech | `com.iflytek.speechcloud`, `com.svox.pico` |
| Phone, contacts list, text messages | `com.android.dialer`, `com.android.contacts`, `com.android.mms` |
| Cell carrier tools | `com.leadcore.carriers`, `com.leadcore.qmservice`, `com.qualcomm.qti.uceShimService`, `com.qualcomm.embms` |
| Android's spare home screen | `com.android.launcher3` |
| Fitness sensor radio (ANT) | `com.dsi.ant.server` |
| Home screen tips, lunar calendar | `com.android.protips`, `com.qualcomm.qti.lunarinfo` |

With the phone and text apps off, the radio can't be used for calls, **including emergency calls**, or text messages.

## What has been tested

All of this comes from **one** ZL60 (Android 8.1, model `ym_258`).

**On the real radio, with the first light build (lite1):**
- It installs once the maker's install lock is off, opens after a restart and fits the screen.
- It used about 16 to 21 MB of memory, against about 125 MB for the normal version.
- It connected to an AllStar node, and the radio's PTT signal reached the app.
- Every button's signal was recorded from the radio.

**On the real radio, with lite4:** it installed as an update and sent voice from the microphone. The person listening heard a short pop from the PTT chirp at the start.

**On the real radio, with lite5, the version here:** it transmits to AllStar and the pop is gone. It leaves out the end of the chirp and the microphone's turn-on click, then fades the voice in. You can talk about 0.65 seconds after pressing PTT; wait for the chirp to end.

**On a PC only, not yet confirmed on a radio:**
- **The fixed button map.** The recorded button presses were replayed through it.
- **A first install with the Windows app, on a radio still set up by the maker.** It passed its tests against a pretend radio. The install steps are the ones that worked by hand.
- **Joining WiFi from the PC.** The app types into the radio's own WiFi screen, so it is the part most likely to need fixing.

**Not confirmed at all:** speaker quality, a GPS fix, a position arriving on APRS, and the Windows app on a PC that has never had a radio connected.

## Install by hand

```
adb shell setprop ro.build.install 1
adb install -r -g OmniLinkHT_1.7.5-lite5_KSUN_ZL60-debug.apk
adb shell pm grant com.omnilink.ht android.permission.WRITE_SECURE_SETTINGS
adb shell run-as com.omnilink.ht pm enable com.omnilink.ht/.HomeMenu
adb shell cmd package set-home-activity com.omnilink.ht/.HomeMenu
```

The first line turns off the maker's install lock until the radio restarts, so it is needed before every install or update.

## Build

- **OmniLink:** JDK 17 and Android SDK 34, then `gradlew.bat assembleDebug`. The APK is in `app/build/outputs/apk/debug/`. A build signed with your own key can't update one signed with another key.
- **Windows app:** in `pc_app`, with the .NET SDK, Python 3 and Android platform-tools: `bash build.sh <omnilink.apk> <out folder> <platform-tools folder>`. It also builds `tests.exe`; run `tests.exe <folder> install` and `tests.exe <folder> edit`. The tests use a pretend radio and never touch a real one.

The app only accepts a radio that reports model `ym_258`. If your ZL60 reports something else, please open an issue with the output of `adb shell getprop ro.product.model`.

Only transmit through nodes you are allowed to use. APRS needs an amateur call sign and your own passcode, and positions sent there are public.
