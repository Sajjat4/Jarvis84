"""Main 4-stage continuous orchestrator for the Jarvis voice assistant."""

from __future__ import annotations

import logging
import signal
import threading
import time
from typing import Callable

from .audio_capture import (
    AdaptiveSpeechRecorder,
    AudioFrameSource,
    MicrophoneDisconnectedError,
    SoundDeviceAudioStream,
)
from .config import JarvisConfig
from .llm_client import LLMClient, LLMTimeoutError, create_llm_client
from .speech_io import (
    SpeechToTextEngine,
    TextToSpeechEngine,
    create_stt_engine,
    create_tts_engine,
    play_confirmation_chime,
)
from .state_machine import AssistantStage, JarvisStateMachine
from .wake_word import WakeWordEngine, create_wake_word_engine

logger = logging.getLogger(__name__)


class JarvisAssistant:
    """
    Executes the continuous, low-latency 4-stage voice workflow:
      Stage 1: Continuous local background audio capture
      Stage 2: Offline wake-word scanning ("Hey Jarvis")
      Stage 3: Confirmation cue -> VAD capture -> STT -> LLM -> TTS
      Stage 4: Stream reset (on reply end or 5s silence) -> Loop back to Stage 1
    """

    def __init__(
        self,
        config: JarvisConfig,
        audio_source: AudioFrameSource | None = None,
        wake_engine: WakeWordEngine | None = None,
        stt_engine: SpeechToTextEngine | None = None,
        llm_client: LLMClient | None = None,
        tts_engine: TextToSpeechEngine | None = None,
        chime_fn: Callable[[int], None] = play_confirmation_chime,
        sleep_fn: Callable[[float], None] = time.sleep,
        clock_fn: Callable[[], float] = time.monotonic,
    ) -> None:
        self.config = config
        self.state = JarvisStateMachine()
        self.recorder = AdaptiveSpeechRecorder(config)

        self.audio_source = audio_source or SoundDeviceAudioStream(
            sample_rate=config.sample_rate,
            frame_length=config.frame_length,
            channels=config.channels,
        )
        self.wake_engine = wake_engine or create_wake_word_engine(config)
        self.stt_engine = stt_engine or create_stt_engine(config)
        self.llm_client = llm_client or create_llm_client(config)
        self.tts_engine = tts_engine or create_tts_engine(config)
        self._chime_fn = chime_fn
        self._sleep_fn = sleep_fn
        self._clock_fn = clock_fn
        self._stop_event = threading.Event()

    def stop(self) -> None:
        """Signals the assistant loop to terminate cleanly."""
        self._stop_event.set()

    def run_forever(self, max_cycles: int | None = None) -> None:
        """
        Runs the continuous 4-stage loop with automatic recovery on microphone disconnect,
        background noise spikes, or API timeouts.
        """
        reconnect_delay = self.config.mic_reconnect_delay_sec
        cycles_handled = 0

        while not self._stop_event.is_set():
            try:
                self.audio_source.start()
                reconnect_delay = self.config.mic_reconnect_delay_sec
                self.state.transition_to(AssistantStage.BACKGROUND_LISTEN, reason="mic online")

                while not self._stop_event.is_set():
                    if max_cycles is not None and cycles_handled >= max_cycles:
                        return
                    self.run_single_iteration()
                    cycles_handled += 1

            except MicrophoneDisconnectedError as exc:
                self.state.recovered_errors += 1
                logger.warning(
                    "Microphone disconnected (%s). Reconnecting in %.1fs...",
                    exc,
                    reconnect_delay,
                )
                self.audio_source.stop()
                self.state.transition_to(AssistantStage.STATE_RESET, reason="mic recovery")
                self._sleep_fn(reconnect_delay)
                reconnect_delay = min(reconnect_delay * 2.0, self.config.max_mic_reconnect_delay_sec)
            except KeyboardInterrupt:
                logger.info("Shutdown requested by user.")
                self.stop()
            except Exception as exc:
                self.state.recovered_errors += 1
                logger.exception("Unexpected loop error recovered safely: %s", exc)
                self.state.transition_to(AssistantStage.STATE_RESET, reason="error recovery")
                self._sleep_fn(1.0)
            finally:
                self.audio_source.stop()

    def run_single_iteration(self) -> bool:
        """
        Processes one audio frame through Stage 1 -> Stage 2, and if "Hey Jarvis" is detected,
        executes Stage 3 and Stage 4 cleanly. Returns True if wake word triggered an activation.
        """
        # Stage 1: Local Background Audio Capture (zero network calls)
        self.state.transition_to(AssistantStage.BACKGROUND_LISTEN)
        frame = self.audio_source.read_frame(timeout_sec=1.5)
        self.recorder.update_ambient_noise(frame)

        # Stage 2: Local Offline Wake-Word Analysis ("Hey Jarvis")
        self.state.transition_to(AssistantStage.WAKE_ANALYSIS)
        if not self.wake_engine.process_frame(frame):
            self.state.transition_to(AssistantStage.BACKGROUND_LISTEN)
            return False

        # Stage 3: Activation (Confirmation Cue -> Active Listen -> STT -> LLM -> TTS)
        self._run_activation_conversation()
        return True

    def _run_activation_conversation(self) -> None:
        """Handles Stage 3 activation and always closes cleanly via Stage 4 reset."""
        self.state.transition_to(AssistantStage.ACTIVE_CONVERSATION, reason="wake word 'Hey Jarvis'")
        timed_out_silent = False

        try:
            if self.config.use_verbal_cue:
                self.tts_engine.speak(self.config.verbal_cue_text)
            else:
                self._chime_fn(self.config.sample_rate)

            recorded = self.recorder.record_command(self.audio_source, clock_fn=self._clock_fn)
            if recorded.timed_out_silent or not recorded.audio_pcm:
                timed_out_silent = True
                return

            transcript = ""
            try:
                transcript = self.stt_engine.transcribe(
                    recorded.audio_pcm,
                    sample_rate=self.config.sample_rate,
                )
            except TimeoutError as exc:
                self.state.recovered_errors += 1
                logger.warning("Speech-to-Text timeout: %s", exc)
                self.tts_engine.speak("Sorry, transcription timed out. Please ask again.")
                return
            except Exception as exc:
                self.state.recovered_errors += 1
                logger.warning("Speech-to-Text error: %s", exc)
                return

            if not transcript:
                logger.info("Background noise filtered (empty transcript); returning to Stage 1.")
                return

            logger.info("User command: %s", transcript)

            try:
                reply = self.llm_client.generate_reply(transcript)
            except LLMTimeoutError as exc:
                self.state.recovered_errors += 1
                logger.warning("LLM timeout: %s", exc)
                reply = "I am sorry, my response timed out. Please try again."
            except Exception as exc:
                self.state.recovered_errors += 1
                logger.error("LLM error: %s", exc)
                reply = "I encountered a temporary service error. Returning to standby."

            logger.info("Jarvis reply: %s", reply)
            self.tts_engine.speak(reply)
        finally:
            # Stage 4: State Reset -> Return immediately to Stage 1 background listening
            self.wake_engine.reset()
            self.state.mark_cycle_completed(timed_out_silent=timed_out_silent)

    def shutdown(self) -> None:
        """Releases audio and wake-word resources on exit."""
        self.stop()
        self.audio_source.stop()
        self.wake_engine.close()


def install_signal_handlers(assistant: JarvisAssistant) -> None:
    """Attaches SIGINT/SIGTERM handlers for clean Ctrl+C exit."""
    def _handle(signum, frame) -> None:
        logger.info("Received signal %s; shutting down Jarvis cleanly.", signum)
        assistant.stop()

    signal.signal(signal.SIGINT, _handle)
    if hasattr(signal, "SIGTERM"):
        signal.signal(signal.SIGTERM, _handle)
