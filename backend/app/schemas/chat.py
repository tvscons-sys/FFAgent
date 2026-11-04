from pydantic import BaseModel, Field

from app.rag.languages import LANGUAGES

SUPPORTED_LANGUAGE_CODES = "auto|" + "|".join(LANGUAGES)


class ChatRequest(BaseModel):
    query: str = Field(..., min_length=1, description="User question to answer")
    language: str = Field(
        default="auto",
        pattern=f"^({SUPPORTED_LANGUAGE_CODES})$",
        description="ISO 639-1 response and voice-input language code",
    )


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
