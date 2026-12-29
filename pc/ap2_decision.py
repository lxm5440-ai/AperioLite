# Unified AssistantDecision card protocol for AP2 PC.
# Matches mobile contract: 2-4 clear options, each describing its effect,
# and internal JSON markers stripped from streamed / spoken output.
from __future__ import annotations

import json
import re
from dataclasses import dataclass, field
from typing import Any, Dict, List, Optional, Tuple

_DECISION_TAG_RE = re.compile(
    r"<ap_decision>\s*(\{.*?\})\s*</ap_decision>", re.DOTALL
)
_DECISION_FENCE_RE = re.compile(
    r"```ap_decision\s*(\{.*?\})\s*```", re.DOTALL
)
_PARTIAL_OPEN_RE = re.compile(r"(?:<ap_decision>|```ap_decision).*$", re.DOTALL)


@dataclass
class DecisionOption:
    id: str
    label: str
    effect: str
    reply: str = ""
    tool: str = ""
    arguments: Dict[str, Any] = field(default_factory=dict)


@dataclass
class AssistantDecision:
    title: str
    options: List[DecisionOption]
    reason: str = ""


def _parse_payload(raw_json: str) -> Optional[AssistantDecision]:
    try:
        data = json.loads(raw_json)
    except Exception:
        return None
    if not isinstance(data, dict):
        return None
    title = str(data.get("title") or data.get("question") or "").strip()
    raw_opts = data.get("options")
    if not title or not isinstance(raw_opts, list):
        return None
    options: List[DecisionOption] = []
    seen_ids = set()
    for idx, item in enumerate(raw_opts):
        if not isinstance(item, dict):
            continue
        label = str(item.get("label") or "").strip()
        effect = str(item.get("effect") or item.get("description") or "").strip()
        if not label or not effect:
            continue
        opt_id = str(item.get("id") or f"opt_{idx + 1}").strip()
        if opt_id in seen_ids:
            continue
        seen_ids.add(opt_id)
        args = item.get("arguments")
        options.append(
            DecisionOption(
                id=opt_id,
                label=label[:60],
                effect=effect[:140],
                reply=str(item.get("reply") or label).strip(),
                tool=str(item.get("tool") or "").strip(),
                arguments=args if isinstance(args, dict) else {},
            )
        )
    # Protocol contract: 2 to 4 actionable options.
    if not (2 <= len(options) <= 4):
        return None
    return AssistantDecision(
        title=title[:120],
        options=options,
        reason=str(data.get("reason") or "").strip()[:200],
    )


def extract_decision(text: str) -> Tuple[str, Optional[AssistantDecision]]:
    """Return (clean_user_text, parsed_decision_or_none)."""
    if not text:
        return "", None
    decision: Optional[AssistantDecision] = None
    for pattern in (_DECISION_TAG_RE, _DECISION_FENCE_RE):
        m = pattern.search(text)
        if m:
            parsed = _parse_payload(m.group(1))
            if parsed is not None:
                decision = parsed
            text = pattern.sub("", text)
    return text.strip(), decision


def strip_decision_markers_for_stream(text: str) -> str:
    """Safe for streaming text & TTS: hides complete or in-progress decision JSON."""
    if not text:
        return ""
    cleaned = _DECISION_TAG_RE.sub("", text)
    cleaned = _DECISION_FENCE_RE.sub("", cleaned)
    cleaned = _PARTIAL_OPEN_RE.sub("", cleaned)
    return cleaned.strip()


def decision_prompt_hint() -> str:
    return (
        "仅当确实需要用户做决定、无法自行查证时，才在回复末尾输出一个决策卡：\n"
        "<ap_decision>{\"title\":\"问题\",\"options\":["
        "{\"id\":\"a\",\"label\":\"选项1\",\"effect\":\"选择后会发生什么\",\"reply\":\"继续执行的指令\"},"
        "{\"id\":\"b\",\"label\":\"选项2\",\"effect\":\"选择后会发生什么\",\"reply\":\"继续执行的指令\"}"
        "]}</ap_decision>\n"
        "选项必须为 2–4 个，每个写清选择后的效果；能自己查清的事直接办，不要弹窗追问。"
    )
