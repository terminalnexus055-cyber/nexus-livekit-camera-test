# Nexus LiveKit Camera Test

Android test app for the TECNO Spark 10C (Android 12, ARM64).

The app sends the physical camera feed of a phone to LiveKit Cloud and shows the camera feed of the other phone in the same room. It supports two phones at the same time: one TECNO Spark 10C and one TECNO Spark 40C.

It uses the official LiveKit Android SDK (`io.livekit:livekit-android:2.32.0`) and the LiveKit Cloud Development Token Server. It does not use an API key or API secret. It does not use Avatarify, GPU processing, WebView, or a virtual camera.

## Configuration

| Item | Value |
| --- | --- |
| Server URL | `wss://nexus-avatar-test-fnwytt24.livekit.cloud` |
| Development Token Server ID | `nexusavatartest-2i545b` |
| Room name | `nexus-camera-test` |
| Participant identity (Spark 10C) | `nexus-spark10c` |
| Participant identity (Spark 40C) | `nexus-spark40c` |

The app gets a token from `TokenSource.fromDevelopmentTokenServer("nexusavatartest-2i545b")`. No API key or API secret is in the app.

> The Development Token Server is for development and testing only. Any client can request a token with any permissions. Do not use it in production.

## What the app does

1. Requests the Android Camera permission at runtime.
2. Starts the local camera preview on launch (after permission is allowed).
3. Lets you choose this phone's identity: **Spark 10C** (`nexus-spark10c`) or **Spark 40C** (`nexus-spark40c`). The app saves the choice. By default it picks Spark 40C on a phone whose model name contains `40C`, else Spark 10C.
4. Shows the remote camera preview at the top and the local camera preview below it.
5. On **Connect**:
   - Fetches a token for room `nexus-camera-test` with the selected identity.
   - Connects to the LiveKit room with the server URL and token from the response.
   - Publishes the physical camera video track.
   - Subscribes to the other phone's video track and shows it.
6. Shows status lines: remote participant, connection, publishing, subscription, and a message line for errors.
7. Handles late join: if the other phone is already in the room, its video shows after connect.
8. On **Disconnect**: leaves the room, stops the preview, and clears the remote view.

Build settings: `minSdk 31` (Android 12), `targetSdk 35`, ABI filter `arm64-v8a` only.

## Project layout

```
app/src/main/java/com/nexus/livekitcameratest/MainActivity.kt   app logic and LiveKit calls
app/src/main/res/layout/activity_main.xml                       touch-friendly screen (two previews)
worker/                                                         Python cloud worker (separate from Android)
worker/worker.py                                                worker code and --check diagnostics
worker/requirements.txt                                         Python dependencies
worker/.env.example                                             environment variable example (no secrets)
worker/README.md                                                worker and Lightning Studio instructions
.github/workflows/build-apk.yml                                 GitHub Actions APK build
scripts/check-token-server.sh                                   token server check
```

## Build with GitHub Actions

Push to `main` or run the workflow manually:

1. Open the repository on GitHub.
2. Open **Actions** > **Build Debug APK** > **Run workflow**.
3. Wait for the green check.
4. Open the run and download the artifact `nexus-livekit-camera-test-debug-apk`.
5. The APK inside is `nexus-livekit-camera-test-debug.apk`.

Local build (needs Java 17 and the Android SDK):

```bash
./gradlew assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```

## Check the Development Token Server

Run the check script on any machine with `curl`:

```bash
bash scripts/check-token-server.sh
```

It sends the same request as the SDK (`POST https://cloud-api.livekit.io/api/v2/sandbox/connection-details` with header `X-Sandbox-ID: nexusavatartest-2i545b`). It passes only if the response has HTTP 200, server URL `wss://nexus-avatar-test-fnwytt24.livekit.cloud`, room name `nexus-camera-test`, and a participant token.

## Two-phone streaming test (Spark 10C and Spark 40C)

1. Install the same APK on both phones.
2. On the Spark 10C: open the app, allow Camera, select **Spark 10C**.
3. On the Spark 40C: open the app, allow Camera, select **Spark 40C**.
4. Check both phones have internet and both show the local preview.
5. Tap **Connect** on both phones.
6. On each phone check:
   - `Connection: Connected`
   - `Publishing: Publishing camera`
   - `Remote participant: nexus-...` (the other phone's identity)
   - `Subscription: Subscribed to nexus-...`
   - The remote preview shows the other phone's camera.
7. Test late join: disconnect one phone, connect it again. Its video must come back on the other phone.
8. Tap **Disconnect** on one phone. The other phone must show `Remote participant: None` and `Subscription: Not subscribed`, and the remote preview must clear.

The two phones must use different identities. If both use the same identity, LiveKit disconnects one of them.

## Python cloud worker

The optional cloud worker joins the same room, subscribes to the phone video, counts frames, and logs FPS. It can publish an unmodified relay track back to the room. Setup, Lightning Studio launch steps, and diagnostics are in [worker/README.md](worker/README.md).

The worker is separate from the Android app. It needs a LiveKit Cloud API key and secret in environment variables. No credentials are in this repository.

## Install the APK on the TECNO Spark 10C

### Option A: with a computer and ADB

1. On the phone, open **Settings > About phone** and tap **Build number** 7 times to enable Developer options.
2. Open **Settings > System > Developer options** and turn on **USB debugging**.
3. Connect the phone to the computer with a USB cable. Accept the USB debugging prompt on the phone.
4. Install the APK:

   ```bash
   adb install -r nexus-livekit-camera-test-debug.apk
   ```

### Option B: directly on the phone

1. Copy `nexus-livekit-camera-test-debug.apk` to the phone (for example, to Downloads).
2. Open the file in the phone's file manager.
3. If Android asks, allow **Install unknown apps** for the file manager.
4. Tap **Install**.
5. Open **Nexus LiveKit Camera Test** from the app list.

The APK is a debug build. Android may show a "Play Protect" warning for an app that was not installed from the Play Store. Choose to continue the install.

## Test on the physical device

1. Open the app.
2. Allow the Camera permission when Android asks.
3. Check that the preview shows the real camera image.
4. Check the phone has a normal internet connection (Wi-Fi or mobile data).
5. Tap **Connect**.
6. Read the status lines:
   - `Connection: Connected`
   - `Publishing: Publishing camera`
   - A message that the camera is published to room `nexus-camera-test`.
7. Open LiveKit Cloud (https://cloud.livekit.io), open the `nexus-avatar-test` project, and open the room list. Room `nexus-camera-test` should show participant `nexus-camera-test-device` with a camera video track. The track should show moving video.
8. To see the video from a second device or computer, join room `nexus-camera-test` with another LiveKit client (for example, a second phone with this app, or a browser test page) while the phone is connected.
9. Tap **Disconnect**. The connection status must change to `Disconnected` and publishing must stop.
10. If something fails, read the message on the screen. For more detail, collect the app log:

    ```bash
    adb logcat -s NexusCameraTest
    ```

## Verification status

| Check | Result |
| --- | --- |
| Development Token Server configured correctly | Verified. `scripts/check-token-server.sh` returned HTTP 200, server URL `wss://nexus-avatar-test-fnwytt24.livekit.cloud`, room `nexus-camera-test`, and a token whose room claim is `nexus-camera-test`. |
| APK compiles | Verified. GitHub Actions run [51457628366](https://github.com/terminalnexus055-cyber/nexus-livekit-camera-test/actions/runs/51457628366) succeeded for commit `a03f9a2` and uploaded `nexus-livekit-camera-test-debug.apk` (about 14 MB). |
| Video transmission on a physical TECNO Spark 10C | **Not tested yet.** Do not treat transmission as working until the steps above pass on the phone. |
| Android build with remote video changes | **Not verified yet.** This change must be built with GitHub Actions (`Build Debug APK`) or locally with `./gradlew assembleDebug`. |
| Two-phone streaming with remote video | **Not tested yet.** Use the two-phone steps above on the real phones. |
| Python worker syntax check | Verified: `python3 -m py_compile worker/worker.py` passes. |
| Python worker dependencies on Linux x86-64 | **Not verified yet.** Install in Lightning Studio with `pip install -r worker/requirements.txt` and run `python worker.py --check`. The development device is Android/Termux and cannot install the Linux wheels. |
| Python worker live connection to LiveKit | **Not tested yet.** Needs real API key and secret in Lightning Studio. |

## Common problems

- **"Camera permission denied"**: open Android Settings > Apps > Nexus LiveKit Camera Test > Permissions > Camera > Allow, then press Connect again.
- **"Token request failed"**: check the phone's internet connection and that the Development Token Server toggle is on in LiveKit Cloud project settings.
- **"Connection failed"**: check the phone's internet connection and that the server URL and token server ID are still valid.
- **"Camera publish failed"**: close other apps that use the camera, then disconnect and connect again.
- **Preview is black**: make sure the Camera permission is allowed and no other app holds the camera.
