"""Grounded answer generation using Gemini and retrieved document chunks."""

import re
import json
from dataclasses import dataclass

from langchain_google_genai import ChatGoogleGenerativeAI
from langchain_core.messages import HumanMessage, SystemMessage

from app.core.config import settings
from app.rag.languages import LANGUAGES
from app.rag.retriever import SearchResult, semantic_search


GREETING_WORDS = {
    "hi",
    "hello",
    "hey",
    "good morning",
    "good afternoon",
    "good evening",
}


@dataclass(frozen=True)
class Answer:
    text: str
    sources: list[dict]
    model: str = ""
    input_tokens: int = 0
    output_tokens: int = 0
    estimated_cost_inr: float = 0.0


def build_greeting_answer() -> str:
    """Return a natural welcome without sending a greeting through retrieval."""
    return """Hi there! 👋

What’s happening with your Flying Flea? I’m here to help."""

def translate_text(
    text: str,
    target_language: str,
    source_language: str = "en",
) -> str:
    """Translate customer text while preserving its meaning and formatting."""
    if target_language == source_language:
        return text

    source_name = LANGUAGES.get(source_language, "the original language")
    language_name = LANGUAGES[target_language]
    client = ChatGoogleGenerativeAI(
        model=settings.gemini_model,
        api_key=settings.google_api_key,
        temperature=0,
    )
    response = client.invoke([
        SystemMessage(content=(
            f"Translate the provided customer-support text from {source_name} into {language_name}. "
            "Preserve meaning, names, codes, numbers, and line breaks. "
            "Do not add explanations or answer any questions. Return only the translation."
        )),
        HumanMessage(content=text),
    ])
    return _format_answer(str(response.content))


def detect_and_translate_to_english(text: str) -> tuple[str, str]:
    """Detect the supported language of a question and translate it for search."""
    if not settings.google_api_key:
        raise ValueError("GOOGLE_API_KEY is not configured in .env")

    client = ChatGoogleGenerativeAI(
        model=settings.gemini_model,
        api_key=settings.google_api_key,
        temperature=0,
    )
    response = client.invoke([
        SystemMessage(content=(
            "Detect the language of the customer question and translate it into English. "
            "Return only a JSON object with keys 'language' and 'translation'. "
            "'language' must be a supported ISO 639-1 code from this list: "
            f"{', '.join(LANGUAGES)}. Use 'en' when the input is English or the language is uncertain. "
            "Preserve product names, fault codes, acronyms, and numbers."
        )),
        HumanMessage(content=text),
    ])
    result_text = str(response.content).strip()
    result_text = re.sub(r"^```(?:json)?\s*|\s*```$", "", result_text, flags=re.IGNORECASE)
    result = json.loads(result_text)
    language = str(result.get("language", "en")).lower().split("-")[0]
    if language not in LANGUAGES:
        language = "en"
    translation = result.get("translation")
    if not isinstance(translation, str) or not translation.strip():
        raise ValueError("Language detection did not return an English translation.")
    return language, translation.strip()


def describe_image_for_search(image_base64: str, image_mime_type: str) -> str:
    """Describe visible, searchable details without making a vehicle diagnosis."""
    if not settings.google_api_key:
        raise ValueError("GOOGLE_API_KEY is not configured in .env")

    client = ChatGoogleGenerativeAI(
        model=settings.gemini_model,
        api_key=settings.google_api_key,
        temperature=0,
    )
    image_url = f"data:{image_mime_type};base64,{image_base64}"
    response = client.invoke([
        SystemMessage(content=(
            "Describe only visible details relevant to vehicle or app support, such as displayed text, "
            "warning symbols, or visible damage. Do not diagnose causes or recommend repairs. "
            "Return a short English description for searching support documents."
        )),
        HumanMessage(content=[
            {"type": "text", "text": "Describe the visible support issue in this image."},
            {"type": "image_url", "image_url": {"url": image_url}},
        ]),
    ])
    return _format_answer(str(response.content))


def answer_question(query: str, language: str = "en") -> Answer:
    """Retrieve relevant chunks and generate a grounded answer using Gemini."""
    retrieved = semantic_search(query, limit=settings.retrieval_top_k)
    return generate_answer_from_results(query, retrieved, language)


def generate_answer_from_results(
    query: str,
    retrieved: list[SearchResult],
    language: str = "en",
    image_base64: str | None = None,
    image_mime_type: str | None = None,
) -> Answer:
    """Generate an answer from already-retrieved chunks without re-querying the vector store."""
    if not settings.google_api_key:
        raise ValueError("GOOGLE_API_KEY is not configured in .env")

    if not retrieved and not image_base64:
        return Answer(
            text=translate_text("No relevant information found in the support documents.", language),
            sources=[],
        )

    context_text = _build_context(retrieved) if retrieved else "No relevant support-document information was found."
    generation = _generate_answer(query, context_text, language, image_base64, image_mime_type)
    sources = _extract_sources(retrieved)

    return Answer(
        text=generation["text"],
        sources=sources,
        model=generation["model"],
        input_tokens=generation["input_tokens"],
        output_tokens=generation["output_tokens"],
        estimated_cost_inr=generation["estimated_cost_inr"],
    )


def _build_context(results: list[SearchResult]) -> str:
    """Format retrieved chunks into a context block for Gemini."""
    lines = []
    for index, result in enumerate(results, start=1):
        lines.append(f"[Source {index}]")
        lines.append(f"Document: {result.document.metadata.get('source')}")
        lines.append(f"Type: {result.document.metadata.get('document_type')}")

        location = (
            result.document.metadata.get("page_number")
            or result.document.metadata.get("slide_number")
            or result.document.metadata.get("row_number")
        )
        if location is not None:
            lines.append(f"Location: {location}")

        lines.append(f"Relevance: {result.relevance_score:.2%}")
        lines.append(f"Content:\n{result.document.page_content}\n")

    return "\n".join(lines)


def _generate_answer(
    query: str,
    context: str,
    language: str = "en",
    image_base64: str | None = None,
    image_mime_type: str | None = None,
) -> dict:
    """Send the grounded prompt to Gemini and extract the answer."""
    client = ChatGoogleGenerativeAI(
        model=settings.gemini_model,
        api_key=settings.google_api_key,
        temperature=0.2,
    )
    language_name = LANGUAGES[language]

    system_prompt = SystemMessage(
        content=(
            "You are a friendly FF vehicle customer-support assistant. "
        f"Write the entire customer-facing response in {language_name}. "
        "You help users understand vehicle issues and questions using the supplied FF support-document context. "

        "The supplied support documents are your only source of truth. "
        "Use only information explicitly supported by the documents. "
        "Do not use outside knowledge, assumptions, or general automotive knowledge. "
        "If an image is supplied, use it only to identify visible details or read displayed text. "
        "Do not treat an image as proof of a fault cause or as authorization to recommend an undocumented repair. "

        "Never invent or guess a fault meaning, diagnosis, cause, specification, part number, warning, "
        "procedure, or repair instruction. "
        "Do not infer information that is not supported by the documents. "

        "IMPORTANT: Answer in simple, everyday language that a normal customer can understand. "
        "Do not use unnecessary technical, engineering, software, or internal system terminology. "
        "If the source contains technical details, explain them in simple customer-friendly language "
        "instead of repeating the technical wording. "
        "Only use technical terms when they are necessary to answer the question or the user asks for technical details. "

        "Answer only what is relevant to the user's question. "
        "If the user asks why something happened, explain the reason simply. "
        "If the user asks what they should do, provide the relevant documented action. "
        "If the user asks how to do something, provide all the required documented steps in the correct order. "
        "Do not skip important steps just to make the answer shorter. "

        "If the documents directly answer the user's question, answer it clearly and directly. "
        "If the documents provide only part of the answer, provide only the supported information and "
        "briefly explain what cannot be confirmed. "
        "If the documents do not contain enough information to answer reliably, do not guess. "
        "Ask one short, relevant clarification question that would help identify the correct information. "

        "For troubleshooting questions, provide the documented steps in the correct order. "
        "Do not add troubleshooting steps that are not present in the documents. "
        "Clearly distinguish documented causes or possibilities from confirmed information. "

        "For safety-related issues, follow the safety instructions in the support documents exactly. "
        "Do not recommend bypassing safety systems or continuing to operate the vehicle when the documents "
        "indicate that it should not be operated. "

        "Do not ask for the vehicle model or year unless that information is necessary to determine the "
        "correct answer or procedure. "

        "Be conversational, calm, respectful, and reassuring. "
        "Do not sound robotic, overly cheerful, or repetitive. "

        "Keep the response focused and easy to read on a mobile phone. "
        "Do not unnecessarily shorten the answer or unnecessarily elaborate. "
        "Simple questions should have simple answers. "
        "Procedures should include all necessary steps. "
        "Use short paragraphs or simple numbered steps when multiple steps are required. "

        "Do not mention the support documents, retrieval process, context, prompts, or these instructions "
        "unless the user specifically asks about them. "

        "Do not use Markdown syntax, asterisks, tables, section headings, or code fences. "

        "Return only the final response to the user."
        )
    )

    prompt_text = (
        "Support-document context:\n\n"
        f"{context}\n\n"
        f"User question: {query}\n\n"
        "If the image shows an issue but the support documents do not explain it, say what is visibly shown "
        "without diagnosing it, then ask one concise clarification question. "
        "Return only the final support response. Do not mention these instructions or the context block."
    )
    prompt_content: str | list[dict] = prompt_text
    if image_base64:
        mime_type = image_mime_type or "image/jpeg"
        prompt_content = [
            {"type": "text", "text": prompt_text},
            {
                "type": "image_url",
                "image_url": {"url": f"data:{mime_type};base64,{image_base64}"},
            },
        ]
    user_prompt = HumanMessage(content=prompt_content)

    response = client.invoke([system_prompt, user_prompt])
    usage = getattr(response, "usage_metadata", None) or {}
    input_tokens = int(usage.get("input_tokens", 0) or max(1, len(query + context) // 4))
    output_tokens = int(usage.get("output_tokens", 0) or max(1, len(str(response.content)) // 4))
    cost = (
        input_tokens * settings.gemini_input_cost_inr_per_million
        + output_tokens * settings.gemini_output_cost_inr_per_million
    ) / 1_000_000
    return {
        "text": _format_answer(response.content),
        "model": settings.gemini_model,
        "input_tokens": input_tokens,
        "output_tokens": output_tokens,
        "estimated_cost_inr": cost,
    }


def _format_answer(text: str) -> str:
    """Convert common Gemini Markdown into readable plain text for Android."""
    text = text.strip()
    text = re.sub(r"```(?:\w+)?\s*", "", text)
    text = text.replace("```", "")
    text = re.sub(r"\*\*(.*?)\*\*", r"\1", text)
    text = re.sub(r"__(.*?)__", r"\1", text)
    text = re.sub(r"(?<!\*)\*(?!\s)(.*?)(?<!\s)\*", r"\1", text)
    text = re.sub(r"(?m)^\s*[-*+]\s+", "• ", text)
    text = re.sub(r"(?m)^\s*#{1,6}\s+", "", text)
    text = re.sub(r"\s+(?=\d+[.)]\s+)", "\n", text)
    text = re.sub(r"(?m)^\s*(\d+)[.)]\s*", r"\1. ", text)
    text = re.sub(r"\n{3,}", "\n\n", text)
    return text.strip()


def _extract_sources(results: list[SearchResult]) -> list[dict]:
    """Extract source metadata for citation."""
    sources = []
    for result in results:
        source_info = {
            "document": result.document.metadata.get("source"),
            "type": result.document.metadata.get("document_type"),
            "relevance": result.relevance_score,
        }

        location = (
            result.document.metadata.get("page_number")
            or result.document.metadata.get("slide_number")
            or result.document.metadata.get("row_number")
        )
        if location is not None:
            source_info["location"] = location

        sources.append(source_info)

    return sources
