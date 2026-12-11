# DriveBridge Emulator

Android head-unit emulator based on [HSD HeadUnit Emulator 0.6.0](https://github.com/SadykovIV/HSD-HeadUnit-Emulator/tree/2c125d801e582b48083d9deabc642ec59d23f454). Install it on a second Android phone, tablet or compatible Android box. That device acts as the head unit and receives projection from a phone with a matching client.

[Download the APK](https://github.com/hp8crn9vmd-code/DriveBridge-Emulator/releases/tag/v0.1.0-android)

## Connections

| Receiver | Transport | Features in this Android port |
| --- | --- | --- |
| CarLife | USB AOA or six-channel Wi‑Fi | H.264, single/multitouch, Home/Back, receive-side PCM, navigation and music metadata when supplied by the phone |
| CarbitLink / EasyConnection | USB AOA or local Wi‑Fi | RAW H.264 and touch. Audio uses the phone's separate Bluetooth route when available |
| WeLink A1 | USB AOA | H.264, touch, Home/Back and PCM for the open A1 profile |

Android 8 or newer, on arm64 or x86-64. For USB, the device running DriveBridge Emulator must support USB host/OTG. Select the **protocol and phone** and grant USB access. Android may ask again after the phone changes to accessory mode. For Wi‑Fi, use a shared local network. CarLife offers phone discovery and direct entry. For CarbitLink, select the Android receiver’s local address and enter it in the sender if discovery is unavailable.

**Demo** plays a local test pattern generated with FFmpeg. **Diagnostics** shows the session status, frame/audio counts and any connection failure. English and Arabic UI are included.

## Scope and verification

This is a development APK. It ports HSD’s receiver side and replaces the desktop GUI, decoding, PCM playback and USB I/O with Android APIs. It includes the CarLife v1 and Honda v2 reference profiles. HSD’s additional authenticated/encrypted CarLife profiles, Huawei HiCar, microphone uplink and USB HID keyboard are outside this version.

Automated tests exercise CarLife negotiation, media, touch and cleanup through six real TCP loopback sockets and a simulated USB transport. They also cover the Android adapter’s alternate-protocol media routing. Physical phone, USB and car compatibility require separate device tests.

## Build

Use JDK 17 or 21, the Android 35 SDK, and a Python 3.11 interpreter for optional bytecode compilation at build time.

```sh
./gradlew :app:assembleDebug :app:lintDebug
PYTHONPATH=app/src/main/python python3 -B -m unittest discover -s tests -v
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`. The GitHub prerelease APK uses a debug signature. Android may require uninstalling it before installing a future build signed with a different key.

## Attribution

[HSD HeadUnit Emulator](https://github.com/SadykovIV/HSD-HeadUnit-Emulator) and [Carlife_on_box](https://github.com/SadykovIV/Carlife_on_box) by SadykovIV and their contributors. This port retains the upstream Apache-2.0 [license](LICENSE), [notice](NOTICE) and [third-party notices](THIRD_PARTY_NOTICES.md). Chaquopy and CPython retain their own licenses. The Android launcher icon and demo are original to this port.
