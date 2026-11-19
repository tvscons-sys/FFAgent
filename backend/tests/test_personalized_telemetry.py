import sqlite3
import gc
from contextlib import closing
from datetime import datetime, timedelta
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace

from langchain_core.documents import Document

from app.cache import redis_cache
from app.chatbot.intent_classifier import classify_question
from app.rag import graph
from app.telemetry import sqlite_provider
from app.telemetry import telemetry_service
from scripts.import_telemetry import import_csv


class StubProvider:
    def __init__(self):
        self.calls = 0

    def fetch_vehicle_snapshot(self, vin):
        self.calls += 1
        return {
            "vehicle_vin": vin,
            "system_id": "provided-system-id",
            "event_timestamp": "2026-06-19 11:38:33.000000 UTC",
            "Display_SoC": 82.0,
            "TPMS_Front": 29.0,
            "TPMS_Rear": 32.0,
            "front_tyre_pressure": 29.0,
            "rear_tyre_pressure": 32.0,
            "SOH": 100.0,
            "telemetry_rows_retrieved": 1,
            "telemetry_columns_retrieved": 7,
            "data_source": "SQLite POC export (static; not live CBP telemetry)",
        }


def test_csv_import_preserves_provided_columns_and_values():
    with TemporaryDirectory() as directory:
        root = Path(directory)
        csv_path = root / "raw.csv"
        database_path = root / "telemetry.sqlite3"
        csv_path.write_text(
            "Vehicle_Actual_VIN,event_timestamp,TPMS_Front\n"
            "TESTVIN,2026-06-19 11:38:33.000000 UTC,29.0\n",
            encoding="utf-8",
        )

        assert import_csv(csv_path, database_path) == 1

        connection = sqlite3.connect(database_path)
        try:
            columns = [row[1] for row in connection.execute("PRAGMA table_info(vehicle_telemetry)")]
            row = connection.execute(
                "SELECT Vehicle_Actual_VIN, event_timestamp, TPMS_Front FROM vehicle_telemetry"
            ).fetchone()
        finally:
            connection.close()
            gc.collect()

        for sidecar in sorted(root.glob("telemetry.sqlite3*")):
            if sidecar.exists():
                sidecar.unlink(missing_ok=True)

    assert columns == ["Vehicle_Actual_VIN", "event_timestamp", "TPMS_Front"]
    assert row == ("TESTVIN", "2026-06-19 11:38:33.000000 UTC", "29.0")


def test_sqlite_provider_fetches_all_imported_dates_for_vehicle():
    with TemporaryDirectory() as directory:
        database_path = Path(directory) / "telemetry.sqlite3"
        with closing(sqlite3.connect(database_path)) as connection:
            with connection:
                connection.execute(
                    "CREATE TABLE vehicle_telemetry "
                    "(Vehicle_Actual_VIN TEXT, event_timestamp TEXT, Display_SoC TEXT)"
                )
                connection.executemany(
                    "INSERT INTO vehicle_telemetry VALUES (?, ?, ?)",
                    [
                        ("TESTVIN", "2026-06-02 18:39:04.000000 UTC", "80.0"),
                        ("OTHER", "2026-06-03 00:00:00.000000 UTC", "50.0"),
                        ("TESTVIN", "2026-06-19 11:38:33.000000 UTC", "98.0"),
                    ],
                )

        rows = sqlite_provider.fetch_vehicle_rows("TESTVIN", database_path)

    assert [row["event_timestamp"] for row in rows] == [
        "2026-06-02 18:39:04.000000 UTC",
        "2026-06-19 11:38:33.000000 UTC",
    ]


def test_sqlite_aggregate_query_returns_one_full_vehicle_summary():
    with TemporaryDirectory() as directory:
        database_path = Path(directory) / "telemetry.sqlite3"
        columns = (
            "Vehicle_Actual_VIN", "system_id", "event_timestamp", "Ride_mode",
            "Vehicle_Mode_L1", "Live_Odo", "Speed", "Display_SoC", "Batt_Pack_SoC",
            "Chrgr_Output_DC_Curr", "Chrgr_Mode", "Chrgr_Plugin", "Cruise_Control_Sts",
            "TPMS_Front",
        )
        with closing(sqlite3.connect(database_path)) as connection:
            with connection:
                column_sql = ", ".join(f'"{column}" TEXT' for column in columns)
                connection.execute(f"CREATE TABLE vehicle_telemetry ({column_sql})")
                start = datetime(2026, 6, 19, 3, 0)
                rows = []
                for index in range(3):
                    timestamp = (start + timedelta(seconds=index * 30)).strftime(
                        "%Y-%m-%d %H:%M:%S.000000 UTC"
                    )
                    rows.append((
                        "TESTVIN", "sys", timestamp, "7", "4", str(10 + index * 0.1),
                        "15", str(82 - index), str(82 - index), "", "", "", "0", "29",
                    ))
                for index in range(5):
                    timestamp = (start + timedelta(minutes=2, seconds=index * 30)).strftime(
                        "%Y-%m-%d %H:%M:%S.000000 UTC"
                    )
                    rows.append((
                        "TESTVIN", "sys", timestamp, "2", "5", "10.2", "0",
                        str(70 + index), str(70 + index), "8", "2", "1", "0", "29",
                    ))
                rows.append((
                    "TESTVIN", "sys", "2026-06-19 03:04:30.000000 UTC", "0", "2",
                    "10.2", "0", "75", "75", "", "", "", "0", "29",
                ))
                placeholders = ", ".join("?" for _ in columns)
                connection.executemany(
                    f"INSERT INTO vehicle_telemetry VALUES ({placeholders})", rows
                )

        snapshot = sqlite_provider.fetch_vehicle_snapshot("TESTVIN", database_path)

    assert snapshot is not None
    assert snapshot["telemetry_rows_retrieved"] == 9
    assert snapshot["current_soc"] == 75
    assert snapshot["soc_observation_count"] == 9
    assert snapshot["soc_recorded_start"] == 82
    assert snapshot["soc_recorded_end"] == 75
    assert snapshot["soc_recorded_min"] == 70
    assert snapshot["soc_recorded_max"] == 82
    assert snapshot["rides"] == 1
    assert snapshot["distance_km"] == 0.2
    assert snapshot["active_ride_mode_samples"] == 3
    assert snapshot["ride_mode_summary"][0]["name"] == "ECO"
    assert snapshot["total_charge_sessions"] == 1
    assert snapshot["charging_sessions"][0]["soc_start"] == 70
    assert snapshot["charging_sessions"][0]["soc_end"] == 74
    assert snapshot["standard_charges"] == 1


def test_vehicle_snapshot_cache_hit_skips_sql_provider(monkeypatch):
    cached = {"vehicle_vin": "TESTVIN", "current_soc": 82.0}
    provider = StubProvider()
    monkeypatch.setattr(redis_cache, "get_snapshot", lambda _vin: cached)

    result = telemetry_service.get_vehicle_snapshot("TESTVIN", provider=provider)

    assert result is cached
    assert provider.calls == 0


def test_vehicle_snapshot_cache_miss_fetches_complete_record_and_caches(monkeypatch):
    provider = StubProvider()
    cached_values = {}
    monkeypatch.setattr(redis_cache, "get_snapshot", lambda _vin: None)
    monkeypatch.setattr(redis_cache, "set_snapshot", lambda vin, snapshot: cached_values.update({vin: snapshot}) or True)

    result = telemetry_service.get_vehicle_snapshot("TESTVIN", provider=provider)

    assert provider.calls == 1
    assert result["TPMS_Front"] == 29.0
    assert result["TPMS_Rear"] == 32.0
    assert result["front_tyre_pressure"] == 29.0
    assert result["rear_tyre_pressure"] == 32.0
    assert result["data_source"].startswith("SQLite POC")
    assert cached_values["TESTVIN"] == result


def test_explicit_refresh_bypasses_cache_and_refreshes_snapshot(monkeypatch):
    provider = StubProvider()
    deleted = []
    monkeypatch.setattr(redis_cache, "get_snapshot", lambda _vin: {"old": True})
    monkeypatch.setattr(redis_cache, "delete_snapshot", lambda vin: deleted.append(vin) or True)
    monkeypatch.setattr(redis_cache, "set_snapshot", lambda _vin, _snapshot: True)

    result = telemetry_service.get_vehicle_snapshot("TESTVIN", refresh=True, provider=provider)

    assert deleted == ["TESTVIN"]
    assert provider.calls == 1
    assert result["TPMS_Front"] == 29.0


def test_personalized_intent_requires_both_sources():
    intent = classify_question("Is my tyre pressure correct?")

    assert intent.kind == "personalized"
    assert intent.needs_vehicle_data is True
    assert intent.needs_knowledge_base is True


def test_instructional_vehicle_question_uses_knowledge_without_customer_snapshot():
    intent = classify_question("How do I maintain my battery?")

    assert intent.kind == "knowledge"
    assert intent.needs_vehicle_data is False
    assert intent.needs_knowledge_base is True


def test_current_vehicle_value_question_uses_snapshot_only():
    intent = classify_question("What is my current battery percentage?")

    assert intent.kind == "vehicle_data"
    assert intent.needs_vehicle_data is True
    assert intent.needs_knowledge_base is False


def test_charging_and_ride_mode_pattern_questions_use_vehicle_snapshot():
    for question in (
        "What is my charging pattern?",
        "How did my battery level change in the recorded data?",
        "How did my battery level change during the recorded data?",
        "How did my battery change during my recorded charging session?",
        "What driving mode do I use most often?",
        "What can you tell me about my recorded riding pattern?",
        "How does my SOC change across rides?",
    ):
        intent = classify_question(question)
        assert intent.needs_vehicle_data is True


def test_personalized_chat_passes_vehicle_snapshot_and_rag_results_to_generator(monkeypatch):
    captured = {}
    monkeypatch.setattr(graph, "detect_and_translate_to_english", lambda query: ("en", query))
    monkeypatch.setattr(graph, "get_faq_suggestions", lambda: [])
    monkeypatch.setattr(graph, "match_faq", lambda _query: None)
    monkeypatch.setattr(graph, "record_chat", lambda _event: None)
    monkeypatch.setattr(
        graph,
        "get_vehicle_snapshot",
        lambda _vin: {"vehicle_vin": "TESTVIN", "TPMS_Front": 29.0, "TPMS_Rear": 32.0},
    )
    manufacturer_result = SimpleNamespace(
        document=Document(
            page_content="The manufacturer recommends the pressure specified in the owner's manual.",
            metadata={"source": "Flying Flea Owner Manual", "page_number": 12},
        ),
        relevance_score=0.9,
    )
    monkeypatch.setattr(graph, "semantic_search", lambda query, limit: [manufacturer_result])

    def generate(query, retrieved, language, image_base64, image_mime_type, vehicle_context):
        captured.update(
            query=query,
            retrieved=retrieved,
            vehicle_context=vehicle_context,
        )
        return SimpleNamespace(
            text="The recommended value could not be verified.",
            sources=[],
            model="test-model",
            input_tokens=1,
            output_tokens=1,
            estimated_cost_inr=0.0,
        )

    monkeypatch.setattr(graph, "generate_answer_from_results", generate)

    result = graph.chat("Is my tyre pressure correct?", "en", vehicle_vin="TESTVIN")

    assert result["faq_match"] is False
    assert captured["query"] == "Is my tyre pressure correct?"
    assert captured["retrieved"] == [manufacturer_result]
    assert "manufacturer recommends" in captured["retrieved"][0].document.page_content
    assert "29.0" in captured["vehicle_context"]
    assert "32.0" in captured["vehicle_context"]