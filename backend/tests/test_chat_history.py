from types import SimpleNamespace

from langchain_core.documents import Document

from app.rag import graph


def test_tyre_follow_up_uses_history_for_routing_retrieval_and_generation(monkeypatch):
    captured = {}
    history = [
        {"role": "user", "text": "What is my tyre pressure?"},
        {"role": "assistant", "text": "The recorded front tyre pressure was 29 psi."},
    ]
    result = SimpleNamespace(
        document=Document(page_content="Tyre pressure guidance", metadata={"source": "manual"}),
        relevance_score=0.9,
    )
    monkeypatch.setattr(graph, "get_faq_suggestions", lambda: [])
    monkeypatch.setattr(graph, "match_faq", lambda _query: None)
    monkeypatch.setattr(graph, "record_chat", lambda _event: None)
    monkeypatch.setattr(graph, "get_vehicle_snapshot", lambda vin: captured.update(vin=vin) or None)
    monkeypatch.setattr(
        graph, "semantic_search", lambda query, limit: captured.update(search=query) or [result]
    )

    def generate(query, retrieved, language, image_base64, image_mime_type, vehicle_context, **kwargs):
        captured.update(query=query, retrieved=retrieved, history=kwargs.get("history"))
        return SimpleNamespace(
            text="I cannot confirm the recommended pressure.", sources=[], model="test",
            input_tokens=1, output_tokens=1, estimated_cost_inr=0.0,
        )

    monkeypatch.setattr(graph, "generate_answer_from_results", generate)

    graph.chat("Is that correct?", "en", vehicle_vin="TESTVIN", history=history)

    assert captured["vin"] == "TESTVIN"
    assert "tyre pressure" in captured["search"].lower()
    assert "Is that correct?" in captured["search"]
    assert captured["retrieved"] == [result]
    assert captured["query"] == "Is that correct?"
    assert captured["history"] == history