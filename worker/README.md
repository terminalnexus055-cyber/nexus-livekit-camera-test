# Nexus LiveKit Cloud Worker (Python)

Cloud worker for the Nexus LiveKit Camera Test project. It joins room
`nexus-camera-test`, subscribes to Android video tracks, counts frames, logs
FPS, and can publish the received frames back as an unmodified relay track.

This folder is separate from the Android app. It uses only the official
LiveKit Python SDK.

## Files

| File | Purpose |
| --- | --- |
| `worker.py` | Worker code and `--check` diagnostics |
| `requirements.txt` | Python dependencies |
| `.env.example` | Example environment variables (no real secrets) |

## 1. Get credentials

In LiveKit Cloud, open project `nexus-avatar-test` > **Settings** > **Keys**.
Create or copy an API key and API secret. Never put these in GitHub.

## 2. Install dependencies

Use Python 3.9 to 3.13 on Linux x86-64 (Lightning Studio default image is fine).

```bash
cd worker
python3 -m venv .venv
source .venv/bin/activate
python -m pip install --upgrade pip
python -m pip install -r requirements.txt
```

On a CPU-only machine, no extra packages are needed. On a CUDA machine, the
same command works. The worker uses the CPU only.

## 3. Configure environment variables

```bash
cp .env.example .env
# Edit .env and set LIVEKIT_API_KEY and LIVEKIT_API_SECRET.
```

Or export the variables in the shell:

```bash
export LIVEKIT_URL="wss://nexus-avatar-test-fnwytt24.livekit.cloud"
export LIVEKIT_ROOM="nexus-camera-test"
export LIVEKIT_API_KEY="..."
export LIVEKIT_API_SECRET="..."
```

Alternative: set `LIVEKIT_TOKEN` to a ready participant token and leave the API
key and secret empty.

## 4. Check before connecting

```bash
python worker.py --check
```

This checks the SDK imports, the settings, and that a token can be created.
It does not join the room. It prints token claims (identity, room, expiry) but
never prints the token signature or the API secret.

Expected last line: `PASS: worker is ready.`

## 5. Run in Lightning Studio

1. Open Lightning Studio and create or open a Studio (CPU is enough; do not
   buy GPU resources for this step).
2. Clone the repository in the Studio terminal:
   ```bash
   git clone https://github.com/terminalnexus055-cyber/nexus-livekit-camera-test.git
   cd nexus-livekit-camera-test/worker
   ```
3. Follow steps 2 and 3 above.
4. Run the worker:
   ```bash
   python worker.py
   ```
5. In Lightning Studio, open the exposed port or terminal output as usual.
   This worker needs only outbound internet access to
   `wss://nexus-avatar-test-fnwytt24.livekit.cloud` (WebSocket over TCP 443).
   It does not open a listening port.
6. Keep the terminal open while testing. Press `Ctrl+C` to stop.

Note: Lightning networking is not tested by this repository. If the connection
fails, the worker logs the error and the token claims. Check the Studio's
internet access first.

## 6. Understand the log output

| Log line | Meaning |
| --- | --- |
| `Connected. Room sid=...` | Worker joined the room |
| `Participant connected: nexus-spark10c` | A phone joined |
| `Subscribed to video: participant=... track_sid=...` | Worker subscribed to a phone camera |
| `First frame received from ...: 1280x720 (... bytes)` | Real video frames are arriving |
| `Video stats: participant=... fps=... total_frames=...` | Frame count and FPS (once per second) |
| `Participant disconnected: ...` | A phone left |
| `Video stream ended ... total_frames=...` | Video stream closed |
| `Disconnected from room: reason=...` | Worker left the room |

## 7. Relay mode (publish back)

To test publishing a processed track, set in `.env`:

```
PUBLISH_RELAY=true
```

With `PUBLISH_RELAY=true`, the worker copies each received frame without
changes to a new local video track `worker-relay` and publishes it to the
room. This is the unmodified frame relay mode for initial testing. It is a
base for adding real processing later in `RelayPublisher.push()`.

If the token has no publish permission, the relay logs an error and
subscription keeps working.

Note: The Android app shows the first remote video track it finds. When the
relay is on and the second phone is connected, the app may show the relay
track instead of the other phone. Check the `Remote participant` label on the
phone. Turn `PUBLISH_RELAY=false` for the two-phone test and set it to `true`
only for relay tests.

## 8. Common problems

| Message | Fix |
| --- | --- |
| `Missing credentials` | Set `LIVEKIT_API_KEY` and `LIVEKIT_API_SECRET`, or `LIVEKIT_TOKEN` |
| `livekit SDK import failed` | Run `pip install -r requirements.txt` inside the active venv |
| `Worker failed: ...` on connect | Check `LIVEKIT_URL` matches the project and the key/secret belong to it |
| No `Subscribed to video` line | Check the phone is connected and publishing in room `nexus-camera-test` |
| `Track subscription failed` | Check token permissions allow subscribe |
| `Relay publish failed` | Check token permissions allow publish |

No credentials are stored in the repository. Keep `.env` local.
