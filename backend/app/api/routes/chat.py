import json
import logging
import queue
import threading

from fastapi import APIRouter, HTTPException
from fastapi.responses import StreamingResponse

from app.rag.graph import chat
from app.rag.generator import classify_chat_issue, generate_chat_title, summarize_ticket_conversation
from app.schemas.chat import (
    ChatIssueRequest, ChatIssueResponse, ChatRequest, ChatResponse, ChatSource,
    ChatTicketSummaryRequest, ChatTicketSummaryResponse,
    ChatTitleRequest, ChatTitleResponse,
)

router = APIRouter()
logger = logging.getLogger(__name__)


@router.post("/chat/issue", responses={503: {"description": "Issue classification is unavailable"}})
def chat_issue_endpoint(request: ChatIssueRequest) -> ChatIssueResponse:
    try:
        result = classify_chat_issue(request.query, [issue.model_dump() for issue in request.issues])
        return ChatIssueResponse(**result)
    except Exception as error:
        raise HTTPException(status_code=503, detail="Issue classification is unavailable") from error


@router.post("/chat/title", responses={503: {"description": "Chat title generation is unavailable"}})
def chat_title_endpoint(request: ChatTitleRequest) -> ChatTitleResponse:
    try:
        return ChatTitleResponse(title=generate_chat_title([message.model_dump() for message in request.messages]))
    except Exception as error:
        raise HTTPException(status_code=503, detail="Chat title generation is unavailable") from error


@router.post("/chat/ticket-summary", responses={503: {"description": "Ticket summary generation is unavailable"}})
def chat_ticket_summary_endpoint(request: ChatTicketSummaryRequest) -> ChatTicketSummaryResponse:
    try:
        result = summarize_ticket_conversation([message.model_dump() for message in request.messages])
        return ChatTicketSummaryResponse(**result)
    except Exception as error:
        raise HTTPException(status_code=503, detail="Ticket summary generation is unavailable") from error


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


@router.post("/chat/stream")
def chat_stream_endpoint(request: ChatRequest) -> StreamingResponse:
    events: queue.Queue[dict] = queue.Queue()

    def run_chat() -> None:
        try:
            history = [message.model_dump() for message in request.history]
            result = chat(
                request.query,
                request.language,
                request.image_base64,
                request.image_mime_type,
                request.vehicle_vin,
                history=history,
                on_token=lambda text: events.put({"type": "token", "text": text}),
            )
            events.put({"type": "done", "response": result})
        except Exception:
            logger.exception("Streaming chat generation failed")
            events.put({"type": "error", "message": "The assistant could not finish this response."})

    def stream_events():
        worker = threading.Thread(target=run_chat, name="ff-chat-stream", daemon=True)
        worker.start()
        while True:
            try:
                event = events.get(timeout=12)
            except queue.Empty:
                yield ": keep-alive\n\n"
                continue
            yield f"data: {json.dumps(event, ensure_ascii=False)}\n\n"
            if event["type"] in {"done", "error"}:
                break

    return StreamingResponse(
        stream_events(),
        media_type="text/event-stream",
        headers={"Cache-Control": "no-cache", "X-Accel-Buffering": "no"},
    )
