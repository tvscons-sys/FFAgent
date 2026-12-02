import base64
import binascii
from typing import Literal

from pydantic import BaseModel, Field, model_validator

from app.rag.languages import LANGUAGES

SUPPORTED_LANGUAGE_CODES = "auto|" + "|".join(LANGUAGES)


class ChatHistoryMessage(BaseModel):
    role: Literal["user", "assistant"]
    text: str = Field(..., min_length=1, max_length=4000)


class ChatTitleRequest(BaseModel):
    messages: list[ChatHistoryMessage] = Field(..., min_length=1, max_length=10)


class ChatTitleResponse(BaseModel):
    title: str = Field(..., min_length=1, max_length=80)


class ChatTicketSummaryRequest(BaseModel):
    messages: list[ChatHistoryMessage] = Field(..., min_length=1, max_length=10)


class ChatTicketSummaryResponse(BaseModel):
    title: str = Field(..., min_length=1, max_length=160)
    summary: str = Field(..., min_length=1, max_length=5000)


class ChatIssueCandidate(BaseModel):
    issue_id: str = Field(..., min_length=1, max_length=128)
    title: str = Field(..., min_length=1, max_length=160)
    last_user_message: str | None = Field(default=None, max_length=4000)
    last_assistant_message: str | None = Field(default=None, max_length=4000)
    is_current: bool = False


class ChatIssueRequest(BaseModel):
    query: str = Field(..., min_length=1, max_length=4000)
    issues: list[ChatIssueCandidate] = Field(default_factory=list, max_length=20)


class ChatIssueResponse(BaseModel):
    action: Literal["existing", "new", "clarify"]
    issue_id: str | None = Field(default=None, max_length=128)
    title: str = Field(..., min_length=1, max_length=160)


class ChatRequest(BaseModel):
    query: str = Field(..., min_length=1, description="User question to answer")
    vehicle_vin: str | None = Field(default=None, min_length=1, max_length=32)
    language: str = Field(
        default="auto",
        pattern=f"^({SUPPORTED_LANGUAGE_CODES})$",
        description="ISO 639-1 response and voice-input language code",
    )
    image_base64: str | None = Field(default=None, max_length=5_600_000)
    image_mime_type: str | None = Field(default=None, pattern=r"^image/(jpeg|png|webp)$")
    session_id: str | None = Field(default=None, min_length=1, max_length=128)
    history: list[ChatHistoryMessage] = Field(default_factory=list, max_length=10)

    @model_validator(mode="after")
    def validate_image_attachment(self):
        if (self.image_base64 is None) != (self.image_mime_type is None):
            raise ValueError("Image data and image MIME type must be supplied together.")
        if self.image_base64 is None:
            return self
        try:
            decoded = base64.b64decode(self.image_base64, validate=True)
        except (binascii.Error, ValueError) as error:
            raise ValueError("Image data must be valid base64.") from error
        if len(decoded) > 4 * 1024 * 1024:
            raise ValueError("Image attachments must be 4 MiB or smaller.")
        return self


class ChatSource(BaseModel):
    document: str | None = None
    type: str | None = None
    location: str | int | None = None
    relevance: float | None = None


class ChatResponse(BaseModel):
    answer: str
    language: str = "en"
    sources: list[ChatSource] = []
    retrieved_count: int = 0
    suggestions: list[str] = []
    faq_match: bool = False
