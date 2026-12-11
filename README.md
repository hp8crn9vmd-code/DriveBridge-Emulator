# DriveBridge Emulator

Android head-unit emulator based on [HSD HeadUnit Emulator 0.6.0](https://github.com/SadykovIV/HSD-HeadUnit-Emulator/tree/2c125d801e582b48083d9deabc642ec59d23f454). Install it on a second Android phone, tablet or compatible Android box to receive projection from a phone with a matching client.

[Download the Android APK](https://github.com/hp8crn9vmd-code/DriveBridge-Emulator/releases/tag/v0.2.1-android)

## Screen profiles

In **Settings**, select **Auto** to negotiate using the current viewport, a preset for conventional, wide, square or portrait displays, or an even custom resolution. The range is 240–4096 pixels per side with a total limit of 8,847,360 pixels. Choose fit or crop, rotation from 0° to 270°, and the requested frame rate. The phone can negotiate a different supported size. The status reports negotiation separately from the first decoded picture. The diagnostic counters show received video, decoded pictures, dropped video and received audio. Use **Full screen** to hide controls and Android **Back** to restore them.

## Connections

| Receiver | Transport | Supported paths in this build |
| --- | --- | --- |
| CarLife | USB AOA or six-channel Wi-Fi | H.264, receive audio, single/multitouch, Home/Back, navigation/music metadata, and Android microphone with explicit consent. Includes v1, Honda v2, and authenticated profiles 2.1, 3.0, 3.1, 4.0 and 4.1 |
| CarbitLink / EasyConnection | USB AOA or local Wi-Fi | RAW H.264 and touch. Audio uses the phone’s separate Bluetooth route when available |
| WeLink A1 | USB AOA | H.264, touch, Home/Back and PCM for the open A1 profile |
| Huawei HiCar | USB network (CDC-NCM) | Native HiChain pairing, HiSight H.264, one touch contact and AAC audio. Requires a working NCM network interface |
| ICCOA CarLink | Bluetooth discovery and Wi-Fi Direct | An adapter for an authorized CarLink receiver SDK, with pairing code, negotiated display, and UIBC touch. The public APK does not contain that SDK |

Android 8 or newer on arm64 or x86-64. USB AOA requires USB host/OTG on the Android receiver. Select the protocol and phone, then grant USB access. Android may prompt again after the phone changes into accessory mode. For Wi-Fi CarLife, connect the devices to the same network and use discovery or the sender’s IP. CarbitLink and HiCar ask which local address to advertise.

For authenticated CarLife, use the channel and CUID issued for your receiver if the phone requires them. The optional registration importer accepts the project’s own OEM JSON, up to 32 KiB, and stores it in app-private storage. Enable **Require CarLife encryption** to wait for the peer’s RSA/AES exchange before video. The app does not ship an OEM registration or ask for system privileges. Choose **Start voice** to allow audio once the phone requests its CarLife microphone stream. With CarLife over USB, **USB keyboard** types text into the focused phone field using the selected US or RU physical layout on the phone.

## ICCOA SDK build

An authorized receiver SDK exposing the `com.ucar.vehiclesdk` API is required for ICCOA radio discovery and projection. For a local integration, place the provider-supplied AAR and its required AAR/JAR dependencies in a local directory. Follow the SDK’s licensing and package-authorization terms. Place any authorized registration asset required by the SDK in that directory’s `assets/` subfolder. Build with `./gradlew :app:assembleDebug -PiccoaSdkDir=/absolute/path/to/sdk`.

The adapter uses the SDK lifecycle and its reported pairing result. It declares Wi-Fi Direct only and forwards touches to the negotiated display. A successful build by itself does not verify Bluetooth advertising, pairing or projection on a phone.

## Build and checks

Use JDK 17 or 21, the Android 35 SDK and a Python 3.11 interpreter for optional build-time bytecode. Install Python `cryptography` for the host tests.

```sh
./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
PYTHONPATH=app/src/main/python python3 -B -m unittest discover -s tests -v
```

The APK uses a development signing certificate and is written to `app/build/outputs/apk/debug/app-debug.apk`. The repository includes the two Android HiChain libraries and their corresponding source/patches and licenses. To rebuild them from pinned inputs on Linux with NDK r27c, CMake, Ninja, Perl, Make and Python 3.12+:

```sh
python3 native/hicar/build_android.py --ndk /path/to/android-ndk-r27c \
  --cache /path/to/build-cache --output app/src/main/jniLibs --licenses app/src/main/assets/licenses/HiCar
```

Automated checks cover screen geometry, bounded video and PCM buffering, and lifecycle ordering when changing sessions. CarLife tests use six live loopback sockets and verify that disconnecting the optional update channel leaves projection running. The launch checks also cover USB simulation, microphone consent, HID reports, RSA/AES and HiCar AAC parsing. The Android workflow exercises local demo rendering and streaming from a test CarLife peer. Hardware USB, HiCar pairing with a physical phone, and ICCOA with a vendor SDK are pending device validation.

## Attribution

[HSD HeadUnit Emulator](https://github.com/SadykovIV/HSD-HeadUnit-Emulator) and [Carlife_on_box](https://github.com/SadykovIV/Carlife_on_box) by SadykovIV and their contributors. This port retains the upstream Apache-2.0 [license](LICENSE), [notice](NOTICE) and [third-party notices](THIRD_PARTY_NOTICES.md). HiCar incorporates components under the licenses shipped with the Android build. SDK providers retain their own terms.
