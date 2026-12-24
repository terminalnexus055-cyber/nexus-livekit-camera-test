#!/usr/bin/env python3
"""Nexus LiveKit cloud worker.

Joins the LiveKit Cloud room used by the Android app, subscribes to incoming
Android video tracks, counts frames and logs FPS. Optionally publishes the
received frames back to the room as an unmodified relay video track.

Credentials come from environment variables (see .env.example). Never commit
real credentials.

Usage:
    python worker.py              # run the worker
    python worker.py --check      # check dependencies and configuration only
"""

from __future__ import annotations

import asyncio
import base64
import json
import logging
import os
import platform
import shutil
import signal
import sys
import time
from dataclasses import dataclass
from datetime import timedelta
from typing import Optional

LOG = logging.getLogger("nexus-worker")

DEFAULT_URL = "wss://nexus-avatar-test-fnwytt24.livekit.cloud"
DEFAULT_ROOM = "nexus-camera-test"
DEFAULT_IDENTITY = "nexus-cloud-worker"
DEFAULT_RELAY_TRACK = "worker-relay"


def env_bool(name: str, default: bool) -> bool:
    raw = os.environ.get(name)
    if raw is None or raw.strip() == "":
        return default
    return raw.strip().lower() in ("1", "true", "yes", "on")


def env_int(name: str, default: int) -> int:
    raw = os.environ.get(name)
    if raw is None or raw.strip() == "":
        return default
    try:
        return int(raw.strip())
    except ValueError:
        LOG.warning("Invalid integer for %s=%r; using %d", name, raw, default)
        return default


@dataclass
class Config:
    url: str
    room: str
    identity: str
    api_key: str
    api_secret: str
    token: str
    publish_relay: bool
    relay_track_name: str
    stats_interval_s: float
    log_level: str


def load_config() -> Config:
    return Config(
        url=os.environ.get("LIVEKIT_URL", DEFAULT_URL).strip(),
        room=os.environ.get("LIVEKIT_ROOM", DEFAULT_ROOM).strip(),
        identity=os.environ.get("WORKER_IDENTITY", DEFAULT_IDENTITY).strip(),
        api_key=os.environ.get("LIVEKIT_API_KEY", "").strip(),
        api_secret=os.environ.get("LIVEKIT_API_SECRET", "").strip(),
        token=os.environ.get("LIVEKIT_TOKEN", "").strip(),
        publish_relay=env_bool("PUBLISH_RELAY", False),
        relay_track_name=os.environ.get("RELAY_TRACK_NAME", DEFAULT_RELAY_TRACK).strip(),
        stats_interval_s=max(0.5, env_int("STATS_INTERVAL_SECONDS", 1)),
        log_level=os.environ.get("LOG_LEVEL", "INFO").strip().upper(),
    )


def setup_logging(level_name: str) -> None:
    level = getattr(logging, level_name, logging.INFO)
    logging.basicConfig(
        level=level,
        format="%(asctime)s %(levelname)s [%(name)s] %(message)s",
        datefmt="%Y-%m-%d %H:%M:%S",
    )
    # Keep third-party logs at a manageable level.
    logging.getLogger("livekit").setLevel(max(level, logging.WARNING))


def build_token(cfg: Config) -> str:
    """Return a participant token from LIVEKIT_TOKEN or from API key/secret."""
    if cfg.token:
        LOG.info("Using LIVEKIT_TOKEN from environment.")
        return cfg.token

    missing = [
        name
        for name, value in (
            ("LIVEKIT_API_KEY", cfg.api_key),
            ("LIVEKIT_API_SECRET", cfg.api_secret),
        )
        if not value
    ]
    if missing:
        raise RuntimeError(
            "Missing credentials. Set LIVEKIT_TOKEN, or set both "
            + " and ".join(missing)
            + ". See worker/.env.example."
        )

    from livekit import api

    grants = api.VideoGrants(
        room_join=True,
        room=cfg.room,
        can_publish=True,
        can_subscribe=True,
    )
    token = (
        api.AccessToken(cfg.api_key, cfg.api_secret)
        .with_identity(cfg.identity)
        .with_name(cfg.identity)
        .with_grants(grants)
        .with_ttl(timedelta(hours=6))
        .to_jwt()
    )
    return token


def describe_token_claims(token: str) -> str:
    """Decode JWT claims for diagnostics. Never prints the signature."""
    try:
        payload_b64 = token.split(".")[1]
        padding = "=" * (-len(payload_b64) % 4)
        payload = json.loads(base64.urlsafe_b64decode(payload_b64 + padding))
        claims = {
            key: payload.get(key)
            for key in ("sub", "name", "iss", "exp", "video")
            if key in payload
        }
        return json.dumps(claims, default=str)
    except Exception as exc:  # noqa: BLE001 - diagnostics must never fail hard
        return f"<could not decode token claims: {exc}>"


class RelayPublisher:
    """Publishes received frames back to the room without modification."""

    def __init__(self, room: "rtc.Room", track_name: str) -> None:
        self._room = room
        self._track_name = track_name
        self._source = None
        self._track = None
        self._width = 0
        self._height = 0
        self._failed = False
        self._size_warned = False
        self.published = False

    async def ensure_published(self, width: int, height: int) -> None:
        if self._source is not None:
            return
        from livekit import rtc

        self._width = width
        self._height = height
        self._source = rtc.VideoSource(width, height)
        self._track = rtc.LocalVideoTrack.create_video_track(
            self._track_name, self._source
        )
        options = rtc.TrackPublishOptions()
        options.source = rtc.TrackSource.SOURCE_CAMERA
        publication = await self._room.local_participant.publish_track(
            self._track, options
        )
        self.published = True
        LOG.info(
            "Relay track published: name=%s sid=%s size=%dx%d",
            self._track_name,
            publication.sid,
            width,
            height,
        )

    async def push(self, frame: "rtc.VideoFrame") -> None:
        if self._failed:
            return
        from livekit import rtc

        try:
            rgba = frame.convert(rtc.VideoBufferType.RGBA)
            await self.ensure_published(rgba.width, rgba.height)
            if rgba.width != self._width or rgba.height != self._height:
                if not self._size_warned:
                    self._size_warned = True
                    LOG.warning(
                        "Frame size %dx%d differs from relay size %dx%d; skipping.",
                        rgba.width,
                        rgba.height,
                        self._width,
                        self._height,
                    )
                return
            self._source.capture_frame(rgba)
        except Exception as exc:  # noqa: BLE001 - relay must not kill subscription
            self._failed = True
            LOG.exception("Relay publish failed: %s", exc)


class VideoConsumer:
    """Reads frames from one remote video track, counts frames and logs FPS."""

    def __init__(
        self,
        track: "rtc.RemoteVideoTrack",
        participant_identity: str,
        relay: Optional[RelayPublisher],
        stats_interval_s: float,
    ) -> None:
        self.track = track
        self.participant_identity = participant_identity
        self.relay = relay
        self.stats_interval_s = stats_interval_s
        self.total_frames = 0
        self._stream = None
        self._task: Optional[asyncio.Task] = None

    def start(self) -> None:
        self._task = asyncio.create_task(self._run(), name=f"video-{self.participant_identity}")

    def cancel(self) -> None:
        if self._task is not None and not self._task.done():
            self._task.cancel()

    async def _run(self) -> None:
        from livekit import rtc

        self._stream = rtc.VideoStream(self.track)
        window_frames = 0
        window_start = time.monotonic()
        first_frame_logged = False
        try:
            async for event in self._stream:
                # Newer SDKs yield VideoFrameEvent; older ones yield VideoFrame.
                frame = getattr(event, "frame", event)
                self.total_frames += 1
                window_frames += 1

                if not first_frame_logged:
                    first_frame_logged = True
                    plain = frame.convert(rtc.VideoBufferType.RGBA)
                    LOG.info(
                        "First frame received from %s: %dx%d (%d bytes)",
                        self.participant_identity,
                        plain.width,
                        plain.height,
                        len(plain.data),
                    )
                    frame = plain
                    first_frame_logged = True

                if self.relay is not None:
                    await self.relay.push(frame)

                now = time.monotonic()
                elapsed = now - window_start
                if elapsed >= self.stats_interval_s:
                    fps = window_frames / elapsed
                    LOG.info(
                        "Video stats: participant=%s fps=%.1f frames_window=%d total_frames=%d size=%dx%d",
                        self.participant_identity,
                        fps,
                        window_frames,
                        self.total_frames,
                        frame.width,
                        frame.height,
                    )
                    window_frames = 0
                    window_start = now
        except asyncio.CancelledError:
            raise
        except Exception as exc:  # noqa: BLE001
            LOG.exception(
                "Video stream error for %s: %s", self.participant_identity, exc
            )
        finally:
            LOG.info(
                "Video stream ended for %s: total_frames=%d",
                self.participant_identity,
                self.total_frames,
            )
            if self._stream is not None:
                try:
                    await self._stream.aclose()
                except Exception:  # noqa: BLE001
                    pass


class Worker:
    def __init__(self, cfg: Config) -> None:
        self.cfg = cfg
        self.room = None
        self.relay: Optional[RelayPublisher] = None
        self._consumers: dict[tuple[str, str], VideoConsumer] = {}
        self._stop = asyncio.Event()

    def request_stop(self) -> None:
        if not self._stop.is_set():
            LOG.info("Stopping worker…")
            self._stop.set()

    def _start_consumer(
        self,
        track: "rtc.RemoteVideoTrack",
        participant_identity: str,
        publication_sid: str,
    ) -> None:
        key = (participant_identity, publication_sid)
        existing = self._consumers.get(key)
        if existing is not None:
            return
        consumer = VideoConsumer(
            track=track,
            participant_identity=participant_identity,
            relay=self.relay,
            stats_interval_s=self.cfg.stats_interval_s,
        )
        self._consumers[key] = consumer
        consumer.start()
        LOG.info(
            "Subscribed to video: participant=%s track_sid=%s",
            participant_identity,
            track.sid,
        )

    def _stop_consumer(self, participant_identity: str, publication_sid: str) -> None:
        consumer = self._consumers.pop((participant_identity, publication_sid), None)
        if consumer is not None:
            consumer.cancel()
            LOG.info(
                "Unsubscribed from video: participant=%s track_sid=%s total_frames=%d",
                participant_identity,
                publication_sid,
                consumer.total_frames,
            )

    async def run(self) -> None:
        from livekit import rtc

        token = build_token(self.cfg)
        LOG.info("Token claims: %s", describe_token_claims(token))

        self.room = rtc.Room()
        self.relay = (
            RelayPublisher(self.room, self.cfg.relay_track_name)
            if self.cfg.publish_relay
            else None
        )

        @self.room.on("participant_connected")
        def on_participant_connected(participant: "rtc.RemoteParticipant") -> None:
            LOG.info("Participant connected: %s", participant.identity)

        @self.room.on("participant_disconnected")
        def on_participant_disconnected(participant: "rtc.RemoteParticipant") -> None:
            LOG.info("Participant disconnected: %s", participant.identity)
            for key in [k for k in self._consumers if k[0] == participant.identity]:
                self._stop_consumer(key[0], key[1])

        @self.room.on("track_published")
        def on_track_published(
            publication: "rtc.RemoteTrackPublication",
            participant: "rtc.RemoteParticipant",
        ) -> None:
            LOG.info(
                "Remote track published: participant=%s track=%s kind=%s",
                participant.identity,
                publication.sid,
                publication.kind,
            )

        @self.room.on("track_subscribed")
        def on_track_subscribed(
            track: "rtc.Track",
            publication: "rtc.RemoteTrackPublication",
            participant: "rtc.RemoteParticipant",
        ) -> None:
            if isinstance(track, rtc.RemoteVideoTrack):
                self._start_consumer(track, participant.identity, publication.sid)
            else:
                LOG.info(
                    "Subscribed to non-video track: participant=%s kind=%s",
                    participant.identity,
                    track.kind,
                )

        @self.room.on("track_unsubscribed")
        def on_track_unsubscribed(
            track: "rtc.Track",
            publication: "rtc.RemoteTrackPublication",
            participant: "rtc.RemoteParticipant",
        ) -> None:
            self._stop_consumer(participant.identity, publication.sid)

        @self.room.on("track_subscription_failed")
        def on_track_subscription_failed(
            participant: "rtc.RemoteParticipant", track_sid: str, error: str
        ) -> None:
            LOG.error(
                "Track subscription failed: participant=%s track_sid=%s error=%s",
                participant.identity,
                track_sid,
                error,
            )

        @self.room.on("disconnected")
        def on_disconnected(reason: str) -> None:
            LOG.warning("Disconnected from room: reason=%s", reason)
            self.request_stop()

        LOG.info(
            "Connecting to %s room '%s' as '%s' (publish_relay=%s)…",
            self.cfg.url,
            self.cfg.room,
            self.cfg.identity,
            self.cfg.publish_relay,
        )
        await self.room.connect(self.cfg.url, token)
        LOG.info(
            "Connected. Room sid=%s local_identity=%s",
            self.room.sid,
            self.room.local_participant.identity,
        )

        # Handle tracks that were already published before this worker joined.
        self._attach_existing_tracks()

        await self._stop.wait()
        await self.shutdown()

    def _attach_existing_tracks(self) -> None:
        from livekit import rtc

        if self.room is None:
            return
        for participant in self.room.remote_participants.values():
            LOG.info("Participant already in room: %s", participant.identity)
            for publication in participant.track_publications.values():
                if publication.kind != rtc.TrackKind.KIND_VIDEO:
                    continue
                track = publication.track
                if isinstance(track, rtc.RemoteVideoTrack):
                    self._start_consumer(track, participant.identity, publication.sid)
                else:
                    LOG.info(
                        "Waiting for subscription to existing video track: participant=%s track_sid=%s",
                        participant.identity,
                        publication.sid,
                    )

    async def shutdown(self) -> None:
        for key in list(self._consumers.keys()):
            consumer = self._consumers.pop(key)
            consumer.cancel()
        # Give the frame loops time to release their streams.
        await asyncio.sleep(0.1)
        if self.room is not None:
            try:
                await self.room.disconnect()
            except Exception as exc:  # noqa: BLE001
                LOG.warning("Disconnect error: %s", exc)
            LOG.info("Worker disconnected from room.")


def run_checks(cfg: Config) -> int:
    """Check dependencies and configuration without joining the room."""
    print("Nexus LiveKit worker diagnostics")
    print(f"Python: {sys.version.split()[0]} ({sys.executable})")
    print(f"Platform: {platform.platform()} ({platform.machine()})")

    ok = True
    try:
        import livekit.rtc as rtc  # noqa: F401
        import livekit.api as api  # noqa: F401

        print(f"livekit SDK: {getattr(rtc, '__version__', 'unknown')}")
    except Exception as exc:  # noqa: BLE001
        print(f"FAIL: livekit SDK import failed: {exc}")
        ok = False

    try:
        import dotenv  # noqa: F401

        print("python-dotenv: OK")
    except Exception as exc:  # noqa: BLE001
        print(f"FAIL: python-dotenv import failed: {exc}")
        ok = False

    cuda_binary = shutil.which("nvidia-smi")
    if cuda_binary:
        print("CUDA: nvidia-smi found (GPU is optional; this worker uses CPU only).")
    else:
        print("CUDA: nvidia-smi not found (not required; worker runs on CPU).")

    print(f"LIVEKIT_URL={cfg.url}")
    print(f"LIVEKIT_ROOM={cfg.room}")
    print(f"WORKER_IDENTITY={cfg.identity}")
    print(f"PUBLISH_RELAY={cfg.publish_relay}")
    print(
        "Credentials: "
        + ("LIVEKIT_TOKEN set" if cfg.token else "API key/secret mode")
    )

    if ok:
        try:
            token = build_token(cfg)
            print(f"Token: OK, claims={describe_token_claims(token)}")
        except Exception as exc:  # noqa: BLE001
            print(f"FAIL: token creation failed: {exc}")
            ok = False

    print("PASS: worker is ready." if ok else "FAIL: fix the errors above.")
    return 0 if ok else 1


async def main_async(cfg: Config) -> int:
    worker = Worker(cfg)

    loop = asyncio.get_running_loop()
    for sig in (signal.SIGINT, signal.SIGTERM):
        try:
            loop.add_signal_handler(sig, worker.request_stop)
        except (NotImplementedError, RuntimeError):
            pass

    try:
        await worker.run()
    except Exception as exc:  # noqa: BLE001
        LOG.exception("Worker failed: %s", exc)
        LOG.error(
            "Check that LIVEKIT_URL is the wss:// URL of the project, that the "
            "credentials belong to that project, and that the room name is correct."
        )
        return 1
    return 0


def main() -> int:
    try:
        from dotenv import load_dotenv
    except ImportError:
        load_dotenv = None

    if load_dotenv is not None:
        load_dotenv()  # loads worker/.env or current directory .env if present

    cfg = load_config()
    setup_logging(cfg.log_level)

    if "--check" in sys.argv[1:]:
        setup_logging("INFO")
        return run_checks(cfg)

    if "-h" in sys.argv[1:] or "--help" in sys.argv[1:]:
        print(__doc__)
        return 0

    return asyncio.run(main_async(cfg))


if __name__ == "__main__":
    sys.exit(main())
