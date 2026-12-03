"""CLI entry point for the Jarvis 4-stage wake-word voice assistant."""

from __future__ import annotations

import argparse
import logging
import sys
from dataclasses import replace

from jarvis.assistant import JarvisAssistant, install_signal_handlers
from jarvis.config import JarvisConfig


def parse_args(argv: list[str]) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Jarvis 4-stage low-latency voice assistant")
    parser.add_argument("--provider", choices=["gemini", "openai"], help="LLM backend")
    parser.add_argument("--wake-engine", choices=["openwakeword", "porcupine"], help="Offline wake engine")
    parser.add_argument("--stt", choices=["faster_whisper", "speech_recognition"], help="Speech-to-text backend")
    parser.add_argument("--tts", choices=["pyttsx3", "edge_tts"], help="Text-to-speech backend")
    parser.add_argument("--verbal-cue", action="store_true", help="Speak 'Yes, sir?' instead of chime")
    parser.add_argument("--debug", action="store_true", help="Enable verbose debug logging")
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    args = parse_args(argv if argv is not None else sys.argv[1:])
    logging.basicConfig(
        level=logging.DEBUG if args.debug else logging.INFO,
        format="%(asctime)s [%(levelname)s] %(name)s: %(message)s",
    )

    config = JarvisConfig.from_env()
    if args.provider:
        config = replace(config, llm_provider=args.provider)
    if args.wake_engine:
        config = replace(config, wake_engine=args.wake_engine)
    if args.stt:
        config = replace(config, stt_engine=args.stt)
    if args.tts:
        config = replace(config, tts_engine=args.tts)
    if args.verbal_cue:
        config = replace(config, use_verbal_cue=True)

    assistant = JarvisAssistant(config=config)
    install_signal_handlers(assistant)
    logging.getLogger(__name__).info("Jarvis is online. Say '%s' to begin.", config.wake_phrase)

    try:
        assistant.run_forever()
    finally:
        assistant.shutdown()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
