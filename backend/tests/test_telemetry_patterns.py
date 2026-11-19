from app.chatbot.context_builder import build_vehicle_context


def test_context_includes_personalized_summary_and_static_data_limits():
    context = build_vehicle_context(
        {
            "vehicle_vin": "TESTVIN",
            "event_timestamp": "2026-06-19 03:03:30 UTC",
            "data_source": "SQLite POC export (static; not live CBP telemetry)",
            "soc_recorded_start": 70.0,
            "soc_recorded_end": 74.0,
            "charging_sessions": [{"soc_gain_percentage_points": 4.0}],
            "active_ride_mode_counts": {"7": 3},
            "active_ride_mode_samples": 3,
            "ride_mode_summary": [
                {"code": 7, "name": "ECO", "samples": 3, "sample_share_percent": 100.0}
            ],
        },
        "What can you tell me about my recorded riding pattern?",
    )

    assert '"7": 3' in context
    assert '"name": "ECO"' in context
    assert '"sample_share_percent": 100.0' in context
    assert "static SQLite POC" in context
    assert "verified Vehicle_Mode_Level_3 mapping" in context
