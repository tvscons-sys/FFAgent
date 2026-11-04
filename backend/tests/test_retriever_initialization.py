from concurrent.futures import ThreadPoolExecutor
from threading import Barrier, Lock
from time import sleep

from app.rag import retriever


def test_concurrent_first_requests_create_one_chroma_client(monkeypatch):
    worker_count = 8
    start_barrier = Barrier(worker_count)
    constructor_lock = Lock()
    constructor_calls = 0
    client = object()

    def create_client(**_kwargs):
        nonlocal constructor_calls
        with constructor_lock:
            constructor_calls += 1
        sleep(0.03)
        return client

    monkeypatch.setattr(retriever, "_retriever_cache", None)
    monkeypatch.setattr(retriever, "create_embeddings", lambda: object())
    monkeypatch.setattr(retriever, "Chroma", create_client)

    def initialize_client():
        start_barrier.wait()
        return retriever.create_retriever()

    with ThreadPoolExecutor(max_workers=worker_count) as executor:
        clients = list(executor.map(lambda _index: initialize_client(), range(worker_count)))

    assert constructor_calls == 1
    assert all(result is client for result in clients)