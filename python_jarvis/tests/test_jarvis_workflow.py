"""Unit tests verifying all 4 stages, 5s silence timeout, mic recovery, and API timeout resilience."""

from __future__ import annotations

import struct
import unittest

from jarvis.audio_capture import MicrophoneDisconnectedError
from jarvis.assistant import JarvisAssistant
from jarvis.config import JarvisConfig
from jarvis.llm_client import LLMTimeoutError
from jarvis.state_machine import AssistantStage


def _pcm_frame(amplitude: int, samples: int = 512) -> bytes:
    return struct.pack(f"<{samples}h", *([amplitude] * samples))


class FakeClock:
    def __init__(self, step_sec: float = 0.5) -> None:
        self.now = 0.0
        self.step_sec = step_sec

    def __call__(self) -> float:
        self.now += self.step_sec
        return self.now


class FakeAudioSource:
    def __init__(self, script: list[bytes | Exception]) -> None:
        self.script = list(script)
        self.starts = 0
        self.stops = 0

    def start(self) -> None:
        self.starts += 1

    def stop(self) -> None:
        self.stops += 1

    def read_frame(self, timeout_sec: float = 1.0) -> bytes:
        if not self.script:
            raise MicrophoneDisconnectedError("end of test stream")
        item = self.script.pop(0)
        if isinstance(item, Exception):
            raise item
        return item


class FakeWakeEngine:
    def __init__(self, trigger_on_calls: set[int]) -> None:
        self.trigger_on_calls = trigger_on_calls
        self.call_count = 0
        self.resets = 0
        self.closed = False

    @property
    def required_frame_length(self) -> int:
        return 512

    def process_frame(self, pcm_bytes: bytes) -> bool:
        self.call_count += 1
        return self.call_count in self.trigger_on_calls

    def reset(self) -> None:
        self.resets += 1

    def close(self) -> None:
        self.closed = True


class FakeSTT:
    def __init__(self, text: str = "what time is it") -> None:
        self.text = text
        self.calls = 0

    def transcribe(self, pcm_bytes: bytes, sample_rate: int = 16_000) -> str:
        self.calls += 1
        return self.text


class FakeLLM:
    def __init__(self, reply: str = "It is 3:30 PM.", error: Exception | None = None) -> None:
        self.reply = reply
        self.error = error
        self.prompts: list[str] = []

    def generate_reply(self, user_text: str) -> str:
        self.prompts.append(user_text)
        if self.error is not None:
            raise self.error
        return self.reply


class FakeTTS:
    def __init__(self) -> None:
        self.spoken: list[str] = []

    def speak(self, text: str) -> None:
        self.spoken.append(text)


class JarvisWorkflowTests(unittest.TestCase):
    def _base_config(self) -> JarvisConfig:
        return JarvisConfig(
            silence_timeout_sec=5.0,
            end_of_speech_pause_sec=1.0,
            min_rms_threshold=300.0,
            mic_reconnect_delay_sec=0.01,
        )

    def test_ambient_audio_never_triggers_stt_or_llm(self) -> None:
        quiet = _pcm_frame(50)
        source = FakeAudioSource([quiet, quiet, quiet])
        wake = FakeWakeEngine(trigger_on_calls=set())
        stt = FakeSTT()
        llm = FakeLLM()
        tts = FakeTTS()

        assistant = JarvisAssistant(
            config=self._base_config(),
            audio_source=source,
            wake_engine=wake,
            stt_engine=stt,
            llm_client=llm,
            tts_engine=tts,
            chime_fn=lambda sr: None,
        )
        self.assertFalse(assistant.run_single_iteration())
        self.assertEqual(stt.calls, 0)
        self.assertEqual(len(llm.prompts), 0)
        self.assertEqual(assistant.state.stage, AssistantStage.BACKGROUND_LISTEN)

    def test_full_4_stage_activation_and_return_to_listen(self) -> None:
        wake_frame = _pcm_frame(1200)
        speech_frame = _pcm_frame(1800)
        silence_frame = _pcm_frame(20)
        # 1 wake frame -> 2 speech frames -> 3 silence frames (end-of-speech pause reached)
        source = FakeAudioSource(
            [wake_frame, speech_frame, speech_frame, silence_frame, silence_frame, silence_frame]
        )
        wake = FakeWakeEngine(trigger_on_calls={1})
        stt = FakeSTT("set a timer for five minutes")
        llm = FakeLLM("Timer set for five minutes.")
        tts = FakeTTS()
        chimes: list[int] = []

        assistant = JarvisAssistant(
            config=self._base_config(),
            audio_source=source,
            wake_engine=wake,
            stt_engine=stt,
            llm_client=llm,
            tts_engine=tts,
            chime_fn=lambda sr: chimes.append(sr),
            clock_fn=FakeClock(step_sec=0.5),
        )
        self.assertTrue(assistant.run_single_iteration())
        self.assertEqual(chimes, [16000])
        self.assertEqual(stt.calls, 1)
        self.assertEqual(llm.prompts, ["set a timer for five minutes"])
        self.assertEqual(tts.spoken, ["Timer set for five minutes."])
        self.assertEqual(assistant.state.completed_cycles, 1)
        self.assertEqual(assistant.state.stage, AssistantStage.BACKGROUND_LISTEN)
        self.assertFalse(assistant.state.active_conversation_open)
        self.assertIn(AssistantStage.STATE_RESET, assistant.state.stage_history)

    def test_five_second_silence_timeout_closes_stream_and_resets_to_stage_1(self) -> None:
        wake_frame = _pcm_frame(1000)
        silence = _pcm_frame(10)
        # 15 silent frames at 0.5s clock step easily exceed the 5.0s cutoff
        source = FakeAudioSource([wake_frame] + [silence] * 15)
        wake = FakeWakeEngine(trigger_on_calls={1})
        stt = FakeSTT()
        llm = FakeLLM()
        tts = FakeTTS()

        assistant = JarvisAssistant(
            config=self._base_config(),
            audio_source=source,
            wake_engine=wake,
            stt_engine=stt,
            llm_client=llm,
            tts_engine=tts,
            chime_fn=lambda sr: None,
            clock_fn=FakeClock(step_sec=0.5),
        )
        self.assertTrue(assistant.run_single_iteration())
        self.assertEqual(assistant.state.silence_timeouts, 1)
        self.assertEqual(stt.calls, 0)
        self.assertEqual(len(llm.prompts), 0)
        self.assertEqual(assistant.state.stage, AssistantStage.BACKGROUND_LISTEN)

    def test_api_timeout_recovers_gracefully_and_returns_to_stage_1(self) -> None:
        wake_frame = _pcm_frame(1000)
        speech_frame = _pcm_frame(1500)
        silence = _pcm_frame(10)
        source = FakeAudioSource([wake_frame, speech_frame, silence, silence, silence])
        wake = FakeWakeEngine(trigger_on_calls={1})
        stt = FakeSTT("check the weather")
        llm = FakeLLM(error=LLMTimeoutError("timed out"))
        tts = FakeTTS()

        assistant = JarvisAssistant(
            config=self._base_config(),
            audio_source=source,
            wake_engine=wake,
            stt_engine=stt,
            llm_client=llm,
            tts_engine=tts,
            chime_fn=lambda sr: None,
            clock_fn=FakeClock(step_sec=0.5),
        )
        self.assertTrue(assistant.run_single_iteration())
        self.assertEqual(assistant.state.recovered_errors, 1)
        self.assertTrue(any("timed out" in msg.lower() for msg in tts.spoken))
        self.assertEqual(assistant.state.stage, AssistantStage.BACKGROUND_LISTEN)

    def test_microphone_disconnect_recovers_without_crashing_loop(self) -> None:
        quiet = _pcm_frame(40)
        source = FakeAudioSource(
            [MicrophoneDisconnectedError("USB mic unplugged"), quiet, quiet]
        )
        wake = FakeWakeEngine(trigger_on_calls=set())
        assistant = JarvisAssistant(
            config=self._base_config(),
            audio_source=source,
            wake_engine=wake,
            stt_engine=FakeSTT(),
            llm_client=FakeLLM(),
            tts_engine=FakeTTS(),
            chime_fn=lambda sr: None,
            sleep_fn=lambda _: None,
        )
        assistant.run_forever(max_cycles=2)
        self.assertGreaterEqual(source.starts, 2)
        self.assertEqual(assistant.state.recovered_errors, 1)
        self.assertEqual(assistant.state.stage, AssistantStage.BACKGROUND_LISTEN)


if __name__ == "__main__":
    unittest.main()
