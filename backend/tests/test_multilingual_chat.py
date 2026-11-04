import pytest
from pydantic import ValidationError

from app.rag.languages import LANGUAGES
from app.schemas.chat import ChatRequest


def test_chat_request_defaults_to_english():
    request = ChatRequest(query="Why is my map not working?")

    assert request.language == "auto"


def test_chat_request_accepts_automatic_language_detection():
    request = ChatRequest(query="Pourquoi ma carte ne fonctionne pas ?", language="auto")

    assert request.language == "auto"


def test_chat_request_accepts_supported_european_language():
    request = ChatRequest(query="Pourquoi ma carte ne fonctionne pas ?", language="fr")

    assert request.language == "fr"


def test_chat_request_rejects_unsupported_language():
    with pytest.raises(ValidationError):
        ChatRequest(query="Hello", language="xx")


def test_supported_languages_cover_eu_official_languages():
    assert len(LANGUAGES) == 24


def test_auto_detected_french_question_uses_english_faq(monkeypatch):
    from app.rag import graph

    monkeypatch.setattr(
        graph,
        "detect_and_translate_to_english",
        lambda _query: ("fr", "Why am I not getting the OTP?"),
    )
    monkeypatch.setattr(graph, "get_faq_suggestions", lambda: [])
    monkeypatch.setattr(
        graph,
        "translate_text",
        lambda _text, language, source_language="en": (
            "Réponse en français" if language == "fr" else _text
        ),
    )
    monkeypatch.setattr(graph, "record_chat", lambda _event: None)

    result = graph.chat("Pourquoi est-ce que je ne reçois pas le code OTP ?", "auto")

    assert result["faq_match"] is True
    assert result["language"] == "fr"
    assert result["answer"] == "Réponse en français"


def test_chat_request_accepts_bounded_supported_image():
    request = ChatRequest(
        query="What does this warning mean?",
        image_base64="aGVsbG8=",
        image_mime_type="image/jpeg",
    )

    assert request.image_mime_type == "image/jpeg"


@pytest.mark.parametrize(
    "image_base64,image_mime_type",
    [
        ("aGVsbG8=", "text/plain"),
        ("not-base64!", "image/jpeg"),
        ("aGVsbG8=", None),
    ],
)
def test_chat_request_rejects_invalid_image_payload(image_base64, image_mime_type):
    with pytest.raises(ValidationError):
        ChatRequest(
            query="What does this warning mean?",
            image_base64=image_base64,
            image_mime_type=image_mime_type,
        )


def test_image_chat_uses_visual_details_for_retrieval(monkeypatch):
    from app.rag import graph

    graph_input = {}
    monkeypatch.setattr(graph, "detect_and_translate_to_english", lambda _query: ("en", "What is this?"))
    monkeypatch.setattr(graph, "describe_image_for_search", lambda *_args: "dashboard warning symbol")
    monkeypatch.setattr(graph, "get_faq_suggestions", lambda: [])
    monkeypatch.setattr(graph, "record_chat", lambda _event: None)

    def invoke(state):
        graph_input.update(state)
        return {
            "answer": "Please check the dashboard warning.",
            "sources": [],
            "retrieved_count": 0,
            "input_tokens": 1,
            "output_tokens": 1,
            "retrieval_latency_ms": 1,
        }

    monkeypatch.setattr(graph.chat_graph, "invoke", invoke)
    result = graph.chat("What is this?", "auto", "aGVsbG8=", "image/jpeg")

    assert result["faq_match"] is False
    assert "dashboard warning symbol" in graph_input["query"]
    assert graph_input["image_base64"] == "aGVsbG8="