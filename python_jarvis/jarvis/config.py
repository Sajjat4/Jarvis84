"""Centralized configuration loader for the Jarvis voice assistant."""

from __future__ import annotations

import os
from dataclasses import dataclass

try:
    from dotenv import load_dotenv
except ImportError:  # Optional in minimal test environments
    load_dotenv = None


@dataclass(frozen=True)
class JarvisConfig:
    """Runtime settings controlling audio capture, wake-word, STT, LLM, and TTS."""

    # Stage 1 & 2: Local Audio + Wake-Word
    sample_rate: int = 16_000
    channels: int = 1
    frame_length: int = 512  # 32 ms frames at 16 kHz for low-latency analysis
    wake_engine: str = "openwakeword"  # "openwakeword" | "porcupine"
    wake_phrase: str = "Hey Jarvis"
    wake_threshold: float = 0.55
    wake_cooldown_sec: float = 1.5
    picovoice_access_key: str = ""
    porcupine_keyword_path: str = ""

    # Stage 3: Active Listening, VAD & Confirmation
    use_verbal_cue: bool = False  # False = subtle chime, True = spoken "Yes, sir?"
    verbal_cue_text: str = "Yes, sir?"
    silence_timeout_sec: float = 5.0  # Mandatory 5-second initial silence cutoff
    end_of_speech_pause_sec: float = 1.1  # Post-speech pause before transcribing
    command_max_sec: float = 15.0
    noise_calibration_frames: int = 15  # ~0.48s ambient calibration at startup
    vad_energy_multiplier: float = 2.6
    min_rms_threshold: float = 350.0

    # Stage 3: STT, LLM & TTS
    stt_engine: str = "faster_whisper"  # "faster_whisper" | "speech_recognition"
    whisper_model: str = "base.en"
    llm_provider: str = "gemini"  # "gemini" | "openai"
    gemini_api_key: str = ""
    gemini_model: str = "gemini-2.5-flash"
    openai_api_key: str = ""
    openai_model: str = "gpt-4o-mini"
    tts_engine: str = "pyttsx3"  # "pyttsx3" | "edge_tts"
    api_timeout_sec: float = 15.0
    max_history_turns: int = 6

    # Resilience
    mic_reconnect_delay_sec: float = 2.0
    max_mic_reconnect_delay_sec: float = 16.0

    @classmethod
    def from_env(cls, env_file: str | None = ".env") -> "JarvisConfig":
        """Loads configuration from environment variables and an optional .env file."""
        if load_dotenv is not None and env_file and os.path.exists(env_file):
            load_dotenv(env_file)

        return cls(
            sample_rate=int(os.getenv("JARVIS_SAMPLE_RATE", "16000")),
            frame_length=int(os.getenv("JARVIS_FRAME_LENGTH", "512")),
            wake_engine=os.getenv("JARVIS_WAKE_ENGINE", "openwakeword").strip().lower(),
            wake_phrase=os.getenv("JARVIS_WAKE_PHRASE", "Hey Jarvis").strip(),
            wake_threshold=float(os.getenv("JARVIS_WAKE_THRESHOLD", "0.55")),
            picovoice_access_key=os.getenv("PICOVOICE_ACCESS_KEY", "").strip(),
            porcupine_keyword_path=os.getenv("PORCUPINE_KEYWORD_PATH", "").strip(),
            use_verbal_cue=os.getenv("JARVIS_USE_VERBAL_CUE", "false").lower() == "true",
            silence_timeout_sec=float(os.getenv("JARVIS_SILENCE_TIMEOUT_SEC", "5.0")),
            command_max_sec=float(os.getenv("JARVIS_COMMAND_MAX_SEC", "15.0")),
            stt_engine=os.getenv("JARVIS_STT_ENGINE", "faster_whisper").strip().lower(),
            whisper_model=os.getenv("JARVIS_WHISPER_MODEL", "base.en").strip(),
            llm_provider=os.getenv("JARVIS_LLM_PROVIDER", "gemini").strip().lower(),
            gemini_api_key=os.getenv("GEMINI_API_KEY", "").strip(),
            gemini_model=os.getenv("JARVIS_GEMINI_MODEL", "gemini-2.5-flash").strip(),
            openai_api_key=os.getenv("OPENAI_API_KEY", "").strip(),
            openai_model=os.getenv("JARVIS_OPENAI_MODEL", "gpt-4o-mini").strip(),
            tts_engine=os.getenv("JARVIS_TTS_ENGINE", "pyttsx3").strip().lower(),
            api_timeout_sec=float(os.getenv("JARVIS_API_TIMEOUT_SEC", "15.0")),
        )
