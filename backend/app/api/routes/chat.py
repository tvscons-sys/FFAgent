from fastapi import APIRouter

from app.rag.graph import chat
from app.schemas.chat import ChatRequest, ChatResponse, ChatSource

router = APIRouter()


@router.post("/chat", response_model=ChatResponse)
def chat_endpoint(request: ChatRequest) -> ChatResponse:
    """Answer a user question using the retrieval and generation pipeline."""
    history = {"history": [message.model_dump() for message in request.history]} if request.history else {}
    result = chat(
        request.query,
        request.language,
        request.image_base64,
        request.image_mime_type,
        request.vehicle_vin,
        **history,
    )

    return ChatResponse(
        answer=result["answer"],
        language=result.get("language", request.language if request.language != "auto" else "en"),
        sources=[
            ChatSource(
                document=item.get("document"),
                type=item.get("type"),
                location=item.get("location"),
                relevance=item.get("relevance"),
            )
            for item in result.get("sources", [])
        ],
        retrieved_count=int(result.get("retrieved_count", len(result.get("sources", [])))),
        suggestions=result.get("suggestions", []),
        faq_match=bool(result.get("faq_match", False)),
    )
