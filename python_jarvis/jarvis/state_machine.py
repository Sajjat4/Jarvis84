"""Explicit 4-stage state machine managing Jarvis voice workflow transitions."""

from __future__ import annotations

import logging
import time
from dataclasses import dataclass, field
from enum import Enum

logger = logging.getLogger(__name__)


class AssistantStage(str, Enum):
    """Strict 4-stage lifecycle matching the continuous low-latency workflow."""

    BACKGROUND_LISTEN = "STAGE_1_AUDIO_CAPTURE"
    WAKE_ANALYSIS = "STAGE_2_WAKE_ANALYSIS"
    ACTIVE_CONVERSATION = "STAGE_3_ACTIVATION_COMMAND"
    STATE_RESET = "STAGE_4_RETURN_TO_LISTEN"


@dataclass
class JarvisStateMachine:
    """Tracks the current workflow stage, active stream flags, and cycle diagnostics."""

    stage: AssistantStage = AssistantStage.BACKGROUND_LISTEN
    active_conversation_open: bool = False
    completed_cycles: int = 0
    silence_timeouts: int = 0
    recovered_errors: int = 0
    last_transition_ts: float = field(default_factory=time.monotonic)
    stage_history: list[AssistantStage] = field(default_factory=list)

    def transition_to(self, next_stage: AssistantStage, reason: str = "") -> None:
        """Records a deterministic stage transition."""
        if self.stage == next_stage:
            return
        prev = self.stage
        self.stage = next_stage
        self.last_transition_ts = time.monotonic()
        self.stage_history.append(next_stage)
        if len(self.stage_history) > 64:
            self.stage_history.pop(0)

        if next_stage == AssistantStage.ACTIVE_CONVERSATION:
            self.active_conversation_open = True
        elif next_stage in (AssistantStage.STATE_RESET, AssistantStage.BACKGROUND_LISTEN):
            self.active_conversation_open = False

        suffix = f" ({reason})" if reason else ""
        logger.info("Transition: %s -> %s%s", prev.value, next_stage.value, suffix)

    def mark_cycle_completed(self, timed_out_silent: bool = False) -> None:
        """Logs completion of an activation cycle and returns to Stage 1."""
        self.transition_to(
            AssistantStage.STATE_RESET,
            reason="5s silence timeout" if timed_out_silent else "response complete",
        )
        if timed_out_silent:
            self.silence_timeouts += 1
        else:
            self.completed_cycles += 1
        self.transition_to(AssistantStage.BACKGROUND_LISTEN, reason="ready for 'Hey Jarvis'")
