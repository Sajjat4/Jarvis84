"""Stage 1 & Stage 3 local audio capture, noise floor calibration, and VAD recording."""

from __future__ import annotations

import logging
import math
import queue
import struct
import time
from collections import deque
from dataclasses import dataclass
from typing import Protocol, Sequence

from .config import JarvisConfig

logger = logging.getLogger(__name__)

try:
    import sounddevice as sd
except ImportError:
    sd = None

try:
    import webrtcvad
except ImportError:
    webrtcvad = None


class MicrophoneDisconnectedError(RuntimeError):
    """Raised when the microphone stream drops, times out, or loses its audio device."""


class AudioFrameSource(Protocol):
    """Abstract frame source enabling deterministic testing without physical audio hardware."""

    def start(self) -> None: ...
    def stop(self) -> None: ...
    def read_frame(self, timeout_sec: float = 1.0) -> bytes: ...


def compute_rms_int16(pcm_bytes: bytes) -> float:
    """Computes root-mean-square energy of mono 16-bit little-endian PCM bytes without numpy dependency."""
    sample_count = len(pcm_bytes) // 2
    if sample_count == 0:
        return 0.0
    samples = struct.unpack(f"<{sample_count}h", pcm_bytes)
    mean_square = sum(s * s for s in samples) / sample_count
    return math.sqrt(mean_square)


class SoundDeviceAudioStream:
    """
    Lightweight, low-power local PCM stream backed by sounddevice.
    Runs completely offline during Stage 1 background listening and recovers cleanly from disconnects.
    """

    def __init__(self, sample_rate: int = 16_000, frame_length: int = 512, channels: int = 1) -> None:
        self.sample_rate = sample_rate
        self.frame_length = frame_length
        self.channels = channels
        self._queue: queue.Queue[bytes] = queue.Queue(maxsize=128)
        self._stream = None
        self._active = False
        self._last_status_error: str | None = None

    def _callback(self, indata, frames: int, time_info, status) -> None:
        if status and (status.input_overflow or status.input_underflow):
            # Track xruns lightly; fatal errors will surface through PortAudio or read timeouts
            logger.debug("Audio callback status flags: %s", status)
        raw = bytes(indata)
        try:
            self._queue.put_nowait(raw)
        except queue.Full:
            # Drop the oldest frame rather than blocking the real-time audio thread
            try:
                self._queue.get_nowait()
                self._queue.put_nowait(raw)
            except queue.Empty:
                pass

    def start(self) -> None:
        """Opens and starts the local microphone stream."""
        if sd is None:
            raise MicrophoneDisconnectedError(
                "sounddevice is not installed. Run `pip install -r requirements.txt`."
            )
        self.stop()
        self._drain_queue()
        self._last_status_error = None
        try:
            self._stream = sd.RawInputStream(
                samplerate=self.sample_rate,
                blocksize=self.frame_length,
                channels=self.channels,
                dtype="int16",
                callback=self._callback,
            )
            self._stream.start()
            self._active = True
            logger.info("Local microphone stream started (%d Hz, %d frames/chunk).", self.sample_rate, self.frame_length)
        except Exception as exc:
            self._active = False
            raise MicrophoneDisconnectedError(f"Failed to open microphone: {exc}") from exc

    def stop(self) -> None:
        """Stops and releases the microphone stream safely."""
        self._active = False
        if self._stream is not None:
            try:
                self._stream.stop()
                self._stream.close()
            except Exception as exc:
                logger.debug("Ignoring error while closing audio stream: %s", exc)
            finally:
                self._stream = None

    def read_frame(self, timeout_sec: float = 1.5) -> bytes:
        """Reads the next fixed-length PCM frame or raises MicrophoneDisconnectedError on stall."""
        if not self._active:
            raise MicrophoneDisconnectedError("Audio stream is not active.")
        if self._stream is not None and not self._stream.active:
            raise MicrophoneDisconnectedError("Microphone stream became inactive.")
        try:
            return self._queue.get(timeout=timeout_sec)
        except queue.Empty as exc:
            raise MicrophoneDisconnectedError("Microphone stream stalled / disconnected.") from exc

    def _drain_queue(self) -> None:
        while not self._queue.empty():
            try:
                self._queue.get_nowait()
            except queue.Empty:
                break


@dataclass
class RecordedCommand:
    """Outcome of Stage 3 active command capture."""

    audio_pcm: bytes
    timed_out_silent: bool
    duration_sec: float


class AdaptiveSpeechRecorder:
    """
    Adaptive VAD + RMS command recorder for Stage 3:
    - Enforces a strict 5-second initial silence timeout before canceling conversation mode.
    - Uses pre-speech ring buffering so initial syllables right after the chime aren't clipped.
    - Stops promptly after end-of-speech pause so replies remain low-latency.
    """

    def __init__(self, config: JarvisConfig) -> None:
        self.config = config
        self._noise_floor = config.min_rms_threshold
        self._vad = None
        if webrtcvad is not None and config.sample_rate in (8000, 16000, 32000, 48000):
            # Mode 2 balances noise rejection with natural speech sensitivity
            self._vad = webrtcvad.Vad(2)

    def update_ambient_noise(self, pcm_bytes: bytes) -> None:
        """Updates slow EMA estimate of ambient background RMS during Stage 1."""
        rms = compute_rms_int16(pcm_bytes)
        # Only track quiet/moderate ambient frames so bursts don't raise floor permanently
        if rms < max(self._noise_floor * 2.2, 2500.0):
            self._noise_floor = (0.95 * self._noise_floor) + (0.05 * rms)

    def is_speech(self, pcm_bytes: bytes) -> bool:
        """Combines adaptive RMS gating with optional WebRTC VAD."""
        rms = compute_rms_int16(pcm_bytes)
        threshold = max(self.config.min_rms_threshold, self._noise_floor * self.config.vad_energy_multiplier)
        if rms < threshold:
            return False

        if self._vad is not None:
            # webrtcvad requires 10/20/30ms subframes (e.g. 320 bytes = 10ms, 640 bytes = 20ms at 16kHz)
            subframe_bytes = int(self.config.sample_rate * 0.02) * 2  # 20ms = 640 bytes at 16kHz
            if len(pcm_bytes) >= subframe_bytes:
                try:
                    return bool(self._vad.is_speech(pcm_bytes[:subframe_bytes], self.config.sample_rate))
                except Exception:
                    pass
        return True

    def record_command(self, audio_source: AudioFrameSource, clock_fn=time.monotonic) -> RecordedCommand:
        """
        Records user speech after confirmation cue.
        Returns timed_out_silent=True if no speech starts within config.silence_timeout_sec (5s).
        """
        start_ts = clock_fn()
        frame_duration_sec = self.config.frame_length / float(self.config.sample_rate)
        pre_roll: deque[bytes] = deque(maxlen=max(4, int(0.30 / frame_duration_sec)))
        captured_frames: list[bytes] = []

        speech_started = False
        last_speech_ts = start_ts

        while True:
            frame = audio_source.read_frame(timeout_sec=1.5)
            now = clock_fn()
            speaking = self.is_speech(frame)

            if not speech_started:
                pre_roll.append(frame)
                if speaking:
                    speech_started = True
                    last_speech_ts = now
                    captured_frames.extend(pre_roll)
                    logger.debug("User speech detected; capturing command.")
                elif (now - start_ts) >= self.config.silence_timeout_sec:
                    logger.info(
                        "No speech within %.1fs; returning to background listen.",
                        self.config.silence_timeout_sec,
                    )
                    return RecordedCommand(
                        audio_pcm=b"",
                        timed_out_silent=True,
                        duration_sec=now - start_ts,
                    )
            else:
                captured_frames.append(frame)
                if speaking:
                    last_speech_ts = now
                elif (now - last_speech_ts) >= self.config.end_of_speech_pause_sec:
                    logger.debug("End of user utterance reached cleanly.")
                    break

                if (now - start_ts) >= self.config.command_max_sec:
                    logger.debug("Max command recording duration reached.")
                    break

        return RecordedCommand(
            audio_pcm=b"".join(captured_frames),
            timed_out_silent=False,
            duration_sec=clock_fn() - start_ts,
        )
