import json
from types import SimpleNamespace

from fastapi.testclient import TestClient

from app.api.routes import chat as chat_route
from app.main import app
from app.rag import generator


def test_generator_streams_chunks_and_returns_final_answer(monkeypatch):
    emitted = []

    class FakeClient:
        def __init__(self, **kwargs):
            pass

        def stream(self, messages):
            yield SimpleNamespace(content="Check ", usage_metadata=None)
            yield SimpleNamespace(content="the connector.", usage_metadata={"input_tokens": 9, "output_tokens": 4})

    monkeypatch.setattr(generator.settings, "google_api_key", "test")
    monkeypatch.setattr(generator, "ChatGoogleGenerativeAI", FakeClient)
    result = generator._generate_answer("Question", "Context", on_token=emitted.append)

    assert emitted == ["Check ", "the connector."]
    assert result["text"] == "Check the connector."
    assert result["input_tokens"] == 9
    assert result["output_tokens"] == 4


def test_stream_endpoint_emits_token_events_and_final_response(monkeypatch):
    def fake_chat(query, language, image_base64, image_mime_type, vehicle_vin, history, on_token):
        on_token("Your ")
        on_token("answer.")
        return {
            "answer": "Your answer.", "language": "en", "sources": [], "retrieved_count": 0,
            "suggestions": [], "faq_match": False,
        }

    monkeypatch.setattr(chat_route, "chat", fake_chat)
    with TestClient(app).stream("POST", "/chat/stream", json={"query": "Question"}) as response:
        body = "".join(response.iter_text())

    assert response.status_code == 200
    events = [json.loads(line[6:]) for line in body.splitlines() if line.startswith("data: ")]
    assert [event["text"] for event in events if event["type"] == "token"] == ["Your ", "answer."]
    assert events[-1]["type"] == "done"
    assert events[-1]["response"]["answer"] == "Your answer."


def test_stream_endpoint_sends_error_event_when_generation_fails(monkeypatch):
    def fail(*args, **kwargs):
        raise RuntimeError("provider failure")

    monkeypatch.setattr(chat_route, "chat", fail)
    response = TestClient(app).post("/chat/stream", json={"query": "Question"})
    assert response.status_code == 200
    assert '"type": "error"' in response.text