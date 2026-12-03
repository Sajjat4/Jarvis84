"""Stage 3 LLM intent processing with strict timeout handling and short-term memory."""

from __future__ import annotations

import logging
from collections import deque
from typing import Protocol

from .config import JarvisConfig

logger = logging.getLogger(__name__)

JARVIS_SYSTEM_PROMPT = (
    "You are Jarvis, a sharp, helpful, polite AI voice assistant. "
    "Respond concisely in natural spoken English (1 to 3 sentences unless the user asks for detail) "
    "without markdown bullet points or formatting symbols."
)


class LLMTimeoutError(TimeoutError):
    """Raised when an upstream LLM provider exceeds api_timeout_sec."""


class LLMClient(Protocol):
    def generate_reply(self, user_text: str) -> str: ...


class GeminiLLMClient:
    """Google Gemini API client using google-genai with timeout & conversation history."""

    def __init__(self, config: JarvisConfig) -> None:
        if not config.gemini_api_key:
            raise ValueError("GEMINI_API_KEY is missing. Set it in .env.")
        try:
            from google import genai
            from google.genai import types
        except ImportError as exc:
            raise RuntimeError("google-genai package is not installed.") from exc

        self._genai = genai
        self._types = types
        self._model = config.gemini_model
        self._timeout_ms = int(config.api_timeout_sec * 1000)
        self._client = genai.Client(
            api_key=config.gemini_api_key,
            http_options=types.HttpOptions(timeout=self._timeout_ms),
        )
        self._history: deque[tuple[str, str]] = deque(maxlen=config.max_history_turns)

    def generate_reply(self, user_text: str) -> str:
        prompt_parts = [JARVIS_SYSTEM_PROMPT]
        for past_user, past_reply in self._history:
            prompt_parts.append(f"User: {past_user}\nJarvis: {past_reply}")
        prompt_parts.append(f"User: {user_text}\nJarvis:")

        try:
            response = self._client.models.generate_content(
                model=self._model,
                contents="\n\n".join(prompt_parts),
            )
            reply = (response.text or "").strip()
            if not reply:
                return "I heard you, but I did not receive a clear response."
            self._history.append((user_text, reply))
            return reply
        except TimeoutError as exc:
            raise LLMTimeoutError(f"Gemini request timed out after {self._timeout_ms}ms") from exc
        except Exception as exc:
            if "timeout" in str(exc).lower() or "timed out" in str(exc).lower():
                raise LLMTimeoutError(f"Gemini request timed out: {exc}") from exc
            raise RuntimeError(f"Gemini API error: {exc}") from exc


class OpenAILLMClient:
    """OpenAI Chat Completions client with strict network timeout."""

    def __init__(self, config: JarvisConfig) -> None:
        if not config.openai_api_key:
            raise ValueError("OPENAI_API_KEY is missing. Set it in .env.")
        try:
            from openai import APITimeoutError, OpenAI
        except ImportError as exc:
            raise RuntimeError("openai package is not installed.") from exc

        self._timeout_exc = APITimeoutError
        self._model = config.openai_model
        self._client = OpenAI(api_key=config.openai_api_key, timeout=config.api_timeout_sec)
        self._history: deque[dict[str, str]] = deque(maxlen=config.max_history_turns * 2)

    def generate_reply(self, user_text: str) -> str:
        messages = [{"role": "system", "content": JARVIS_SYSTEM_PROMPT}, *list(self._history)]
        messages.append({"role": "user", "content": user_text})
        try:
            completion = self._client.chat.completions.create(
                model=self._model,
                messages=messages,
                temperature=0.6,
            )
            reply = (completion.choices[0].message.content or "").strip()
            if not reply:
                return "I am sorry, I could not formulate an answer."
            self._history.append({"role": "user", "content": user_text})
            self._history.append({"role": "assistant", "content": reply})
            return reply
        except self._timeout_exc as exc:
            raise LLMTimeoutError(f"OpenAI request timed out: {exc}") from exc
        except Exception as exc:
            raise RuntimeError(f"OpenAI API error: {exc}") from exc


def create_llm_client(config: JarvisConfig) -> LLMClient:
    if config.llm_provider == "openai":
        return OpenAILLMClient(config)
    return GeminiLLMClient(config)
