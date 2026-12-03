"""Stage 2 offline wake-word detection for 'Hey Jarvis' (openWakeWord & Porcupine)."""

from __future__ import annotations

import logging
import struct
import time
from typing import Protocol

from .config import JarvisConfig

logger = logging.getLogger(__name__)


class WakeWordEngine(Protocol):
    """Interface for completely local offline wake-word scanning."""

    @property
    def required_frame_length(self) -> int: ...

    def process_frame(self, pcm_bytes: bytes) -> bool: ...
    def reset(self) -> None: ...
    def close(self) -> None: ...


class OpenWakeWordDetector:
    """
    Offline wake-word engine using openWakeWord's built-in 'hey_jarvis' model.
    Requires no external API calls or Picovoice access key.
    """

    def __init__(self, threshold: float = 0.55, cooldown_sec: float = 1.5) -> None:
        try:
            import numpy as np
            from openwakeword.model import Model
            import openwakeword
        except ImportError as exc:
            raise RuntimeError(
                "openwakeword is not installed. Run `pip install openwakeword`."
            ) from exc

        # Ensure default pretrained models (including hey_jarvis) are cached locally
        try:
            openwakeword.utils.download_models(["hey_jarvis"])
        except Exception as exc:
            logger.debug("openWakeWord model download skipped/cached: %s", exc)

        self._np = np
        self._model = Model(wakeword_models=["hey_jarvis"], inference_framework="onnx")
        self._threshold = threshold
        self._cooldown_sec = cooldown_sec
        self._last_trigger_ts = 0.0

    @property
    def required_frame_length(self) -> int:
        return 1280  # 80ms step is native for openWakeWord (handles 512-sample buffering smoothly)

    def process_frame(self, pcm_bytes: bytes) -> bool:
        if not pcm_bytes:
            return False
        now = time.monotonic()
        if (now - self._last_trigger_ts) < self._cooldown_sec:
            return False

        samples = self._np.frombuffer(pcm_bytes, dtype=self._np.int16)
        prediction = self._model.predict(samples)
        for key, score in prediction.items():
            if "jarvis" in key.lower() and float(score) >= self._threshold:
                self._last_trigger_ts = now
                self.reset()
                logger.info("Wake word detected (%s=%.3f)", key, float(score))
                return True
        return False

    def reset(self) -> None:
        try:
            self._model.reset()
        except Exception:
            pass

    def close(self) -> None:
        self.reset()


class PorcupineWakeWordDetector:
    """Offline wake-word engine using Picovoice Porcupine ('hey jarvis')."""

    def __init__(self, access_key: str, keyword_path: str = "", sensitivity: float = 0.6) -> None:
        if not access_key:
            raise ValueError("PICOVOICE_ACCESS_KEY is required when using Porcupine wake-word engine.")
        try:
            import pvporcupine
        except ImportError as exc:
            raise RuntimeError("pvporcupine is not installed. Run `pip install pvporcupine`.") from exc

        if keyword_path:
            self._porcupine = pvporcupine.create(
                access_key=access_key,
                keyword_paths=[keyword_path],
                sensitivities=[sensitivity],
            )
        else:
            self._porcupine = pvporcupine.create(
                access_key=access_key,
                keywords=["hey jarvis"],
                sensitivities=[sensitivity],
            )
        self._buffer: list[int] = []

    @property
    def required_frame_length(self) -> int:
        return int(self._porcupine.frame_length)

    def process_frame(self, pcm_bytes: bytes) -> bool:
        count = len(pcm_bytes) // 2
        if count == 0:
            return False
        samples = struct.unpack(f"<{count}h", pcm_bytes)
        self._buffer.extend(samples)

        needed = self.required_frame_length
        triggered = False
        while len(self._buffer) >= needed:
            chunk = self._buffer[:needed]
            self._buffer = self._buffer[needed:]
            if self._porcupine.process(chunk) >= 0:
                triggered = True
        if triggered:
            self._buffer.clear()
        return triggered

    def reset(self) -> None:
        self._buffer.clear()

    def close(self) -> None:
        self._buffer.clear()
        self._porcupine.delete()


def create_wake_word_engine(config: JarvisConfig) -> WakeWordEngine:
    """Instantiates the configured offline wake-word detector."""
    engine = config.wake_engine.lower()
    if engine == "porcupine":
        return PorcupineWakeWordDetector(
            access_key=config.picovoice_access_key,
            keyword_path=config.porcupine_keyword_path,
            sensitivity=config.wake_threshold,
        )
    if engine == "openwakeword":
        return OpenWakeWordDetector(
            threshold=config.wake_threshold,
            cooldown_sec=config.wake_cooldown_sec,
        )
    raise ValueError(f"Unsupported wake_engine '{config.wake_engine}'. Choose 'openwakeword' or 'porcupine'.")
