# V70 Cast

Mirrors an Android phone's screen to the dash of a 9bot scooter. No root needed. Android 10 or newer.

**Status:** the protocol is tested on a computer against a simulated dash as well as on a real V70. The 5- and 7-inch modes have not been tried on a real scooter yet.

| Choose | For example | Picture sent |
| --- | --- | --- |
| 4.3 inch | V70 | 480×272 JPEG, 10 fps |
| 5 inch | M5 | 848×480 H.264, 30 fps |
| 7 inch | E300P | 1024×600 H.264 over KCP, 25 fps |

The formats come from CarWithin, which reports them working on real 4.3, 5 and 7-inch Ninebot dashes. Nobody has confirmed the M5 or E300P specifically.

## Install

Connect the phone by USB with USB debugging on, then run `adb install -r v70cast.apk`. Or copy the APK to the phone and open it.

## First test (parked)

1. Choose your **dash screen size**, then turn on Wi-Fi and Bluetooth. Don't have the Ninebot app casting.
2. Put the dash in navigation casting mode, either way:
   - **Pair once:** Find my scooter → Pair → press P when told. This writes a new Bluetooth key to the scooter, so the Ninebot app may need pairing again. Keep a physical key or NFC card with you.
   - **Without pairing:** start *Send test pattern* first, then start navigation casting in the Ninebot app.
3. Tap **Send test pattern**. Tap your dash if it appears in the list.
4. Colour bars on the dash mean it works. Stop, then tap **Cast my screen** and choose the entire screen.

If it doesn't work, use **Share log**.

## Limits

- Android stops screen capture when the phone locks, so the phone screen stays on (it can be dimmed).
- Protected video (Netflix and similar) shows black.
- Picture only: no sound, and no touch from the dash.

## Build and test

`./build.sh` needs a JDK 17+, Android build-tools 35.0.0 and platform 35.

## Licence

AGPL-3.0 (see LICENSE). The Ninebot protocol code derives from [CarWithin](https://github.com/xmz28/CarWithin). KCP is MIT (see licenses/).
