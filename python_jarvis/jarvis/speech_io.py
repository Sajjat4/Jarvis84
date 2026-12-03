"""Stage 3 audio confirmation chime, Speech-to-Text (STT), and Text-to-Speech (TTS)."""

from __future__ import annotations

import asyncio
import io
import logging
import os
import tempfile
import time
import wave
from typing import Protocol

from .config import JarvisConfig

logger = logging.getLogger(__name__)


class SpeechToTextEngine(Protocol):
    def transcribe(self, pcm_bytes: bytes, sample_rate: int = 16_000) -> str: ...


class TextToSpeechEngine(Protocol):
    def speak(self, text: str) -> None: ...


def play_confirmation_chime(sample_rate: int = 16_000) -> None:
    """
    Synthesizes and plays a subtle two-note ascending confirmation chime cleanly in memory.
    Never fails the assistant if the playback device is temporarily busy.
    """
    try:
        import numpy as np
        import sounddevice as sd

        dur_a = 0.08
        dur_b = 0.12
        t_a = np.linspace(0, dur_a, int(sample_rate * dur_a), endpoint=False)
        t_b = np.linspace(0, dur_b, int(sample_rate * dur_b), endpoint=False)

        tone_a = 0.18 * np.sin(2 * np.pi * 660.0 * t_a) * np.hanning(len(t_a))
        tone_b = 0.20 * np.sin(2 * np.pi * 880.0 * t_b) * np.hanning(len(t_b))
        chime = np.concatenate([tone_a, tone_b]).astype(np.float32)

        sd.play(chime, samplerate=sample_rate, blocking=True)
    except Exception as exc:
        logger.debug("Confirmation chime skipped (playback unavailable): %s", exc)


def pcm_to_wav_bytes(pcm_bytes: bytes, sample_rate: int = 16_000, channels: int = 1) -> bytes:
    """Wraps raw 16-bit mono PCM bytes into an in-memory WAV container."""
    buf = io.BytesIO()
    with wave.open(buf, "wb") as wf:
        wf.setnchannels(channels)
        wf.setsampwidth(2)
        wf.setframerate(sample_rate)
        wf.writeframes(pcm_bytes)
    return buf.getvalue()


class FasterWhisperSTT:
    """Offline low-latency speech-to-text using faster-whisper."""

    def __init__(self, model_size: str = "base.en") -> None:
        try:
            from faster_whisper import WhisperModel
        except ImportError as exc:
            raise RuntimeError("faster-whisper is not installed.") from exc
        self._model = WhisperModel(model_size, device="cpu", compute_type="int8")

    def transcribe(self, pcm_bytes: bytes, sample_rate: int = 16_000) -> str:
        if not pcm_bytes:
            return ""
        wav_data = pcm_to_wav_bytes(pcm_bytes, sample_rate=sample_rate)
        with io.BytesIO(wav_data) as bio:
            segments, _ = self._model.transcribe(bio, vad_filter=True, language="en")
            return " ".join(seg.text.strip() for seg in segments if seg.text).strip()


class SpeechRecognitionSTT:
    """Fallback Speech-to-Text adapter using the SpeechRecognition library."""

    def __init__(self, timeout_sec: float = 10.0) -> None:
        try:
            import speech_recognition as sr
        except ImportError as exc:
            raise RuntimeError("SpeechRecognition is not installed.") from exc
        self._sr = sr
        self._recognizer = sr.Recognizer()
        self._timeout_sec = timeout_sec

    def transcribe(self, pcm_bytes: bytes, sample_rate: int = 16_000) -> str:
        if not pcm_bytes:
            return ""
        audio_data = self._sr.AudioData(pcm_bytes, sample_rate, 2)
        try:
            return str(self._recognizer.recognize_google(audio_data)).strip()
        except self._sr.UnknownValueError:
            return ""
        except self._sr.RequestError as exc:
            raise TimeoutError(f"Speech recognition API failed: {exc}") from exc


class Pyttsx3TTS:
    """Cross-platform offline natural TTS using pyttsx3."""

    def __init__(self, rate: int = 185) -> None:
        try:
            import pyttsx3
        except ImportError as exc:
            raise RuntimeError("pyttsx3 is not installed.") from exc
        self._pyttsx3 = pyttsx3
        self._rate = rate

    def speak(self, text: str) -> None:
        clean = text.strip()
        if not clean:
            return
        try:
            engine = self._pyttsx3.init()
            engine.setProperty("rate", self._rate)
            # Ensure clean sentence cadence and wait briefly for OS audio sink tail drain
            spoken_text = clean if clean.endswith((".", "!", "?", "।")) else f"{clean}."
            engine.say(spoken_text)
            engine.runAndWait()
            time.sleep(0.20)
        except Exception as exc:
            logger.error("TTS playback error: %s", exc)


class EdgeNeuralTTS:
    """Optional neural voice TTS via edge-tts + sounddevice playback."""

    def __init__(self, voice: str = "en-GB-RyanNeural") -> None:
        self._voice = voice

    def speak(self, text: str) -> None:
        clean = text.strip()
        if not clean:
            return
        try:
            import edge_tts

            async def _synth() -> str:
                tmp = tempfile.NamedTemporaryFile(suffix=".mp3", delete=False)
                tmp.close()
                communicate = edge_tts.Communicate(clean, self._voice)
                await communicate.save(tmp.name)
                return tmp.name

            mp3_path = asyncio.run(_synth())
            try:
                # Try simple system player fallback or fall back to pyttsx3
                import subprocess

                subprocess.run(
                    ["ffplay", "-nodisp", "-autoexit", "-loglevel", "quiet", mp3_path],
                    check=True,
                    timeout=30,
                )
            finally:
                if os.path.exists(mp3_path):
                    os.remove(mp3_path)
        except Exception as exc:
            logger.warning("edge-tts failed (%s); falling back to pyttsx3.", exc)
            Pyttsx3TTS().speak(clean)


def create_stt_engine(config: JarvisConfig) -> SpeechToTextEngine:
    if config.stt_engine == "speech_recognition":
        return SpeechRecognitionSTT(timeout_sec=config.api_timeout_sec)
    try:
        return FasterWhisperSTT(model_size=config.whisper_model)
    except Exception as exc:
        logger.warning("faster-whisper unavailable (%s); falling back to SpeechRecognition.", exc)
        return SpeechRecognitionSTT(timeout_sec=config.api_timeout_sec)


def create_tts_engine(config: JarvisConfig) -> TextToSpeechEngine:
    if config.tts_engine == "edge_tts":
        return EdgeNeuralTTS()
    return Pyttsx3TTS()
