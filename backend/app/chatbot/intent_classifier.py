"""Lightweight routing for vehicle, knowledge, and personalized questions."""

import logging
import re
from dataclasses import dataclass

logger = logging.getLogger(__name__)

PERSONALIZED_TERMS = re.compile(
    r"\b(recommend(?:ed|ation)?|correct|within|normal|good|healthy|improve|efficient|"
    r"drain(?:ing)?|overheat(?:ing)?|overheat|not starting|won't start|should i)\b",
    re.IGNORECASE,
)
VEHICLE_TERMS = re.compile(
    r"\b(current|currently|how many|how much|percentage|battery|batteries|level|soc|ride|rides|kilomet(?:er|re)s?|"
    r"kms?|distance|speed|range|pressure|soh|health|temperature|temp|charging|charged|charge|"
    r"driving|mode|pattern|habit|often)\b|"
    r"\bwhat (?:is|are) my\b",
    re.IGNORECASE,
)
INSTRUCTIONAL_TERMS = re.compile(
    r"\b(how do i|how can i|how to|maintain|maintenance|change|set|use|what does|"
    r"meaning of|explain)\b",
    re.IGNORECASE,
)
TROUBLESHOOTING_TERMS = re.compile(
    r"\b(why|issue|problem|fault|drain(?:ing)?|not starting|won't start|overheat(?:ing)?|"
    r"warning|error|abnormal|lower than expected)\b",
    re.IGNORECASE,
)
PERSONAL_TELEMETRY_TERMS = re.compile(
    r"\b(soc|ride mode|driving mode|charging (?:pattern|session)|charge session)\b|"
    r"\b(?:battery|batteries|soc|charge level)\b.{0,80}\b(?:change|changed|gain|loss|charging)\b|"
    r"\b(?:change|changed|gain|loss|charging)\b.{0,80}\b(?:battery|batteries|soc|charge level)\b",
    re.IGNORECASE,
)


@dataclass(frozen=True)
class QuestionIntent:
    kind: str
    needs_vehicle_data: bool
    needs_knowledge_base: bool


def classify_question(question: str) -> QuestionIntent:
    personalized = bool(PERSONALIZED_TERMS.search(question))
    vehicle_related = bool(VEHICLE_TERMS.search(question))
    troubleshooting = bool(TROUBLESHOOTING_TERMS.search(question)) and vehicle_related

    if personalized or troubleshooting:
        intent = QuestionIntent("personalized" if personalized else "troubleshooting", True, True)
    elif vehicle_related and (
        not INSTRUCTIONAL_TERMS.search(question) or PERSONAL_TELEMETRY_TERMS.search(question)
    ):
        intent = QuestionIntent("vehicle_data", True, False)
    else:
        intent = QuestionIntent("knowledge", False, True)

    logger.info(
        "Question type identified: %s (vehicle_data=%s, knowledge_base=%s)",
        intent.kind,
        intent.needs_vehicle_data,
        intent.needs_knowledge_base,
    )
    return intent