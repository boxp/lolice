"""boxp-prompt-cache: one Codex prompt-cache bucket for Task Board notification turns (BOXP-1317).

Spec: vault Projects/hermes-webhook-prompt-cache/spec.md.

Hermes v1.0.0 derives ``prompt_cache_key`` and the Codex ``session_id`` / ``x-client-request-id`` headers
from the physical session id. Every webhook delivery opens a new session, so the Codex backend (which only
matches its cache inside one ``session_id``) misses on the ~37k-token prefix every notification shares
(system prompt, tool definitions, the route's skill), although that prefix is byte-identical.

This ``llm_request`` middleware rewrites only those three values, for platform ``webhook`` on provider
``openai-codex``, to a hash of the system prompt and the name-sorted tool definitions. The system prompt is
``instructions`` when set; on the ChatGPT Codex route Hermes sends it as the first ``input`` item (role
``developer``) instead, and that item is hashed.
Stage 1 changes nothing else in the request: input, instructions, tools, model, reasoning and the other headers are
sent as built, and Hermes' own session id, transcript and delivery stay untouched. Any failure leaves the
request unchanged. Off unless ``BOXP_WEBHOOK_SHARED_PROMPT_CACHE`` is exactly ``"true"``.

Stage 2 (``BOXP_WEBHOOK_SKILL_AS_DEVELOPER`` exactly ``"true"``, on top of stage 1): GPT-5.6+ matches its cache only at
message ends, and the route's skill (~29k tokens, identical every time) shares one user message with the event text,
so only system prompt + tools hit. The skill text is sent as a second leading developer message and the event stays
in the user message; the two texts joined are the original, character for character.
"""
from __future__ import annotations

import copy
import hashlib
import json
import logging
import os
from typing import Any, Optional

_log = logging.getLogger(__name__)

SWITCH = "BOXP_WEBHOOK_SHARED_PROMPT_CACHE"
SKILL_SWITCH = "BOXP_WEBHOOK_SKILL_AS_DEVELOPER"
VERSION_TAG = "boxp-webhook-v1"
_HEADERS = ("session_id", "x-client-request-id")
# Hermes agent/skill_commands.py: the opening of a skill turn and the line before the caller's instruction.
_SKILL_OPENING = "[IMPORTANT: The user has invoked the \""
_INSTRUCTION_MARKER = "The user has provided the following instruction alongside the skill invocation: "


def _canonical(value: Any) -> str:
    return json.dumps(value, sort_keys=True, ensure_ascii=False, separators=(",", ":"))


def system_prompt(request: dict) -> Optional[str]:
    """Rule 1: ``instructions:`` + instructions, else ``first-input:`` + the canonical first input item when it
    is a developer / system message, else None."""
    instructions = request.get("instructions")
    if isinstance(instructions, str) and instructions:
        return "instructions:" + instructions
    items = request.get("input")
    if isinstance(items, list) and items and isinstance(items[0], dict) \
            and items[0].get("role") in ("developer", "system"):
        return "first-input:" + _canonical(items[0])
    return None


def shared_key(prompt: str, tools: Any) -> str:
    """Rule 2: ``pck_`` + sha256(tag, system prompt, name-sorted canonical tools)[:24]."""
    tool_list = [t for t in (tools or []) if isinstance(t, dict)]
    if len(tool_list) != len(tools or []):
        raise ValueError("unexpected tool entry")
    ordered = sorted(tool_list, key=lambda t: str(t.get("name") or t.get("type") or ""))
    content = f"{VERSION_TAG}\x00{prompt}\x00{_canonical(ordered)}"
    return "pck_" + hashlib.sha256(content.encode("utf-8")).hexdigest()[:24]


def split_skill_turn(items: Any) -> Optional[list]:
    """Rules 6-7: input with the skill text of the first user message as its own developer message, or None when the
    shape differs. The cut is before the FIRST marker, so event text can never end up in the developer message."""
    if not isinstance(items, list) or len(items) < 2 or not all(isinstance(i, dict) for i in items[:2]):
        return None
    first, turn = items[0], items[1]
    if first.get("role") != "developer" or turn.get("role") != "user":
        return None
    content = turn.get("content")
    part = None
    if isinstance(content, list):
        if len(content) != 1 or not isinstance(content[0], dict) or content[0].get("type") != "input_text":
            return None
        part = content[0]
        content = part.get("text")
    if not isinstance(content, str) or not content.startswith(_SKILL_OPENING):
        return None
    cut = content.find(_INSTRUCTION_MARKER)
    if cut < 0 or not content[cut + len(_INSTRUCTION_MARKER):].strip():
        return None
    skill = {"type": "message", "role": "developer", "content": [{"type": "input_text", "text": content[:cut]}]}
    tail = content[cut:]
    event = {**turn, "content": tail if part is None else [{**part, "text": tail}]}
    return [first, skill, event, *items[2:]]


def _rewrite(request: Any, platform: Any, provider: Any) -> Optional[dict]:
    if os.environ.get(SWITCH) != "true":
        return None
    if platform != "webhook" or provider != "openai-codex":
        return None
    if not isinstance(request, dict) or "prompt_cache_key" not in request:
        return None
    prompt = system_prompt(request)
    if prompt is None:
        return None
    key = shared_key(prompt, request.get("tools"))
    new = copy.deepcopy(request)
    new["prompt_cache_key"] = key
    headers = new.get("extra_headers")
    if isinstance(headers, dict):
        for name in _HEADERS:
            if name in headers:
                headers[name] = key
    if os.environ.get(SKILL_SWITCH) == "true":
        new["input"] = split_skill_turn(new.get("input")) or new.get("input")
    return new


def llm_request(request: Any = None, platform: Any = None, provider: Any = None, **_: Any) -> Optional[dict]:
    try:
        new = _rewrite(request, platform, provider)
    except Exception as exc:  # rule 5: send the request as built
        _log.warning("boxp-prompt-cache: left unchanged (%s)", type(exc).__name__)
        return None
    if new is None:
        return None
    return {"request": new, "source": "boxp-prompt-cache", "reason": "webhook shared prompt-cache scope"}


def register(ctx) -> None:
    ctx.register_middleware("llm_request", llm_request)
