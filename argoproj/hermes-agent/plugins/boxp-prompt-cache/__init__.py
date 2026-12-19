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
Nothing else in the request changes: input, instructions, tools, model, reasoning and the other headers are
sent as built, and Hermes' own session id, transcript and delivery stay untouched. Any failure leaves the
request unchanged. Off unless ``BOXP_WEBHOOK_SHARED_PROMPT_CACHE`` is exactly ``"true"``.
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
VERSION_TAG = "boxp-webhook-v1"
_HEADERS = ("session_id", "x-client-request-id")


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
