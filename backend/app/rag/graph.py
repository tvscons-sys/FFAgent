"""LangGraph workflow for grounded support answers."""

import logging
import re
from time import perf_counter
from typing import Any, TypedDict

from langgraph.graph import END, START, StateGraph

from app.core.config import settings
from app.core.admin_metrics import record_chat
from app.chatbot.context_builder import build_vehicle_context
from app.chatbot.intent_classifier import QuestionIntent, classify_question
from app.rag.faq import get_faq_suggestions, match_faq
from app.rag.generator import (
    build_greeting_answer,
    detect_and_translate_to_english,
    describe_image_for_search,
    generate_answer_from_results,
    translate_text,
)
from app.rag.retriever import SearchResult, semantic_search
from app.telemetry.telemetry_service import get_vehicle_snapshot

logger = logging.getLogger(__name__)


class ChatState(TypedDict):
    query: str
    original_query: str
    language: str
    image_base64: str | None
    image_mime_type: str | None
    retrieved: list[SearchResult]
    answer: str
    sources: list[dict]
    retrieved_count: int
    retrieval_latency_ms: float
    intent: QuestionIntent
    vehicle_context: str | None
    history: list[dict[str, str]]
    stream_callback: Any


def _retrieve_documents(state: ChatState) -> dict[str, Any]:
    """Run semantic retrieval and store the ranked context."""
    started = perf_counter()
    if not state["intent"].needs_knowledge_base:
        logger.info("RAG retrieval skipped for %s question", state["intent"].kind)
        results = []
    else:
        logger.info("RAG retrieval executing for %s question", state["intent"].kind)
        results = semantic_search(state["query"], limit=settings.retrieval_top_k)
        logger.info(
            "RAG retrieved %d references: %s",
            len(results),
            [
                {
                    "document": result.document.metadata.get("source"),
                    "location": result.document.metadata.get("page_number")
                    or result.document.metadata.get("slide_number")
                    or result.document.metadata.get("row_number"),
                }
                for result in results
            ],
        )
    return {
        "retrieved": results,
        "retrieved_count": len(results),
        "sources": [
            {
                "document": result.document.metadata.get("source"),
                "type": result.document.metadata.get("document_type"),
                "location": (
                    result.document.metadata.get("page_number")
                    or result.document.metadata.get("slide_number")
                    or result.document.metadata.get("row_number")
                ),
                "relevance": result.relevance_score,
            }
            for result in results
        ],
        "retrieval_latency_ms": round((perf_counter() - started) * 1000, 1),
    }


def _generate_response(state: ChatState) -> dict[str, Any]:
    """Generate a grounded answer from the retrieved chunks."""
    history = {"history": state["history"]} if state.get("history") else {}
    stream_callback = state.get("stream_callback")
    stream = {"on_token": stream_callback} if stream_callback else {}
    result = generate_answer_from_results(
        state.get("original_query", state["query"]),
        state["retrieved"],
        state["language"],
        state.get("image_base64"),
        state.get("image_mime_type"),
        state.get("vehicle_context"),
        **history,
        **stream,
    )
    return {
        "answer": result.text,
        "sources": result.sources,
        "retrieved_count": len(result.sources),
        "model": result.model,
        "input_tokens": result.input_tokens,
        "output_tokens": result.output_tokens,
        "estimated_cost_inr": result.estimated_cost_inr,
    }


workflow = StateGraph(ChatState)
workflow.add_node("retrieve", _retrieve_documents)
workflow.add_node("generate", _generate_response)
workflow.add_edge(START, "retrieve")
workflow.add_edge("retrieve", "generate")
workflow.add_edge("generate", END)
chat_graph = workflow.compile()


def _references_previous_turn(query: str) -> bool:
    references_context = bool(re.search(
        r"\b(it|its|that|this|those|these|they|them|their|same|above|previous|what about|how about)\b",
        query,
        re.IGNORECASE,
    ))
    elliptical = query.strip().lower().rstrip("?.!") in {"why", "how", "what next", "what now"}
    return references_context or elliptical


def _follow_up_query(query: str, language: str, history: list[dict[str, str]]) -> tuple[str, bool]:
    if not _references_previous_turn(query):
        return query, False
    previous_questions = []
    for message in reversed(history):
        if message["role"] != "user":
            continue
        previous_english = translate_text(message["text"], "en", language)
        previous_questions.append(previous_english)
        if not _references_previous_turn(previous_english):
            break
    if not previous_questions:
        return query, False
    return "\n".join([*reversed(previous_questions), query]), True


def chat(
    query: str,
    language: str = "en",
    image_base64: str | None = None,
    image_mime_type: str | None = None,
    vehicle_vin: str | None = None,
    history: list[dict[str, str]] | None = None,
    on_token=None,
) -> dict[str, Any]:
    """Execute the retrieval -> generation workflow for one user question."""
    if not query or not query.strip():
        raise ValueError("Query cannot be empty.")

    clean_query = query.strip()
    logger.info("Customer question received: %s", clean_query)
    if language == "auto":
        response_language, english_query = detect_and_translate_to_english(clean_query)
    else:
        response_language = language
        english_query = translate_text(clean_query, "en", language)
    contextual_query, is_follow_up = _follow_up_query(english_query, response_language, history or [])
    search_query = contextual_query
    if image_base64:
        visual_summary = describe_image_for_search(image_base64, image_mime_type or "image/jpeg")
        search_query = f"{search_query}\nVisible issue details: {visual_summary}"
    suggestions = get_faq_suggestions()
    if response_language != "en":
        translated_suggestions = translate_text("\n".join(suggestions), response_language)
        suggestions = translated_suggestions.splitlines()

    if not image_base64 and english_query.lower() in {"hi", "hello", "hey", "good morning", "good afternoon", "good evening"}:
        greeting = build_greeting_answer()
        if response_language != "en":
            greeting = translate_text(greeting, response_language)
        if on_token:
            on_token(greeting)
        record_chat({
            "query": clean_query,
            "answer": greeting,
            "model": "rule-based greeting",
            "input_tokens": 0,
            "output_tokens": 0,
            "total_tokens": 0,
            "estimated_cost_inr": 0,
            "latency_ms": 0,
            "retrieval_latency_ms": 0,
            "retrieved_count": 0,
            "sources": [],
        })
        return {
            "answer": greeting,
            "sources": [],
            "retrieved_count": -1,
            "suggestions": suggestions,
            "faq_match": False,
            "language": response_language,
        }

    intent = classify_question(contextual_query)
    vehicle_context = None
    if intent.needs_vehicle_data:
        try:
            snapshot = get_vehicle_snapshot(vehicle_vin)
        except LookupError as error:
            logger.warning("Vehicle telemetry unavailable: %s", error)
            snapshot = None
        vehicle_context = build_vehicle_context(snapshot, contextual_query)

    faq_match = None if image_base64 or intent.needs_vehicle_data or is_follow_up else match_faq(english_query)
    if faq_match is not None:
        faq_answer = translate_text(faq_match["answer"], response_language)
        if on_token:
            on_token(faq_answer)
        record_chat({
            "query": clean_query,
            "answer": faq_answer,
            "model": "faq-rule",
            "input_tokens": 0,
            "output_tokens": 0,
            "total_tokens": 0,
            "estimated_cost_inr": 0,
            "latency_ms": 0,
            "retrieval_latency_ms": 0,
            "retrieved_count": 0,
            "sources": [],
        })
        return {
            "answer": faq_answer,
            "sources": [],
            "retrieved_count": 0,
            "suggestions": suggestions,
            "faq_match": True,
            "language": response_language,
        }

    started = perf_counter()
    graph_input = {
        "query": search_query,
        "original_query": clean_query,
        "language": response_language,
        "image_base64": image_base64,
        "image_mime_type": image_mime_type,
        "intent": intent,
        "vehicle_context": vehicle_context,
        "history": history or [],
    }
    if on_token:
        graph_input["stream_callback"] = on_token
    result = chat_graph.invoke(graph_input)
    response = {
        "answer": result.get("answer", "No relevant information found in the support documents."),
        "sources": result.get("sources", []),
        "retrieved_count": int(result.get("retrieved_count", 0)),
        "suggestions": suggestions,
        "faq_match": False,
        "language": response_language,
    }
    input_tokens = int(result.get("input_tokens", 0))
    output_tokens = int(result.get("output_tokens", 0))
    # Some provider responses omit usage metadata; keep the admin row useful.
    if input_tokens == 0:
        input_tokens = max(1, len(clean_query) // 4)
    if output_tokens == 0:
        output_tokens = max(1, len(response["answer"]) // 4)
    record_chat({
        "query": clean_query,
        "answer": response["answer"],
        "model": result.get("model", settings.gemini_model),
        "input_tokens": input_tokens,
        "output_tokens": output_tokens,
        "total_tokens": input_tokens + output_tokens,
        "estimated_cost_inr": float(result.get("estimated_cost_inr", 0)),
        "latency_ms": round((perf_counter() - started) * 1000, 1),
        "retrieval_latency_ms": float(result.get("retrieval_latency_ms", 0)),
        "retrieved_count": response["retrieved_count"],
        "sources": response["sources"],
    })
    logger.info("Final response generated for question type %s", intent.kind)
    return response