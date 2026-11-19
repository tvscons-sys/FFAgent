"""Build grounded prompt context from the complete cached telemetry snapshot."""

import json
import logging
from typing import Any

logger = logging.getLogger(__name__)


def build_vehicle_context(snapshot: dict[str, Any] | None, question: str) -> str:
    if snapshot is None:
        return (
            "Vehicle telemetry: No matching vehicle record is available. Do not infer or invent "
            "the customer's current vehicle values."
        )

    normalized_question = question.lower()
    field_groups = {
        ("tyre", "tire", "pressure"): ("TPMS_Front", "TPMS_Rear", "front_tyre_pressure", "rear_tyre_pressure"),
        ("battery", "soc", "percentage", "charge"): (
            "Display_SoC", "Batt_Pack_SoC", "current_soc", "current_battery_soc",
            "SOH", "Batt_Temp_Max", "total_charge_sessions", "total_soc_charged",
            "soc_observation_count", "soc_recorded_start", "soc_recorded_end",
            "soc_recorded_min", "soc_recorded_max", "soc_recorded_change",
            "telemetry_window_start_ist", "telemetry_window_end_ist", "charging_sessions",
        ),
        ("health", "soh"): ("SOH",),
        ("temperature", "temp", "overheat"): (
            "Batt_Temp_Max", "Batt_Temp_Min", "Motor_Temp_1", "Motor_Temp_2", "MCU_Temp",
        ),
        ("ride", "speed", "efficient", "improve"): (
            "rides", "distance_km", "avg_speed", "top_speed", "ride_duration_seconds", "Ride_mode",
            "Ride_Mode_Set", "active_ride_mode_counts", "active_ride_mode_samples", "ride_mode_summary",
            "mode_distance_km", "no_of_days_ridden", "most_km_single_day", "total_km",
            "average_km_per_day", "cruise_control_km", "soc_consumed",
            "telemetry_window_start_ist", "telemetry_window_end_ist",
        ),
        ("kilometer", "kilometre", "km", "distance", "odo", "travel"): (
            "Odometer", "Live_Odo", "current_odo", "distance_km",
        ),
        ("range",): ("Vehicle_Range", "DTE_Range"),
        ("charging", "charged", "charge"): (
            "total_charge_sessions", "charge_duration", "total_soc_charged", "Chrgr_Mode",
            "Chrgr_Plugin", "Chrgr_Output_DC_Curr", "charging_sessions",
            "daily_charge_summary", "evaluated_charge_sessions", "charged_below_20",
            "charged_20_to_80", "charged_above_80", "rapid_charges", "standard_charges",
            "trickle_charges", "telemetry_window_start_ist", "telemetry_window_end_ist",
        ),
        ("mode", "pattern", "habit", "often"): (
            "active_ride_mode_counts", "active_ride_mode_samples", "ride_mode_summary", "Ride_mode",
            "Ride_Mode_Set", "telemetry_window_start_ist", "telemetry_window_end_ist",
        ),
    }
    selected_fields = {
        field
        for terms, fields in field_groups.items()
        if any(term in normalized_question for term in terms)
        for field in fields
    }
    selected_fields.update(("vehicle_vin", "event_timestamp", "data_source"))
    relevant_snapshot = {name: snapshot.get(name) for name in selected_fields if name in snapshot}
    actual_values = {name: value for name, value in relevant_snapshot.items() if value is not None}
    logger.info(
        "Actual vehicle values used for question %r: %s",
        question,
        json.dumps(actual_values, ensure_ascii=True, sort_keys=True),
    )
    return (
        "Vehicle telemetry snapshot (actual values only; static SQLite POC export, not live CBP):\n"
        + json.dumps(relevant_snapshot, ensure_ascii=True, sort_keys=True)
        + "\nNull means that signal was unavailable in the export. Do not replace missing values. "
        "ride_mode_summary names use the verified Vehicle_Mode_Level_3 mapping. Describe its percentages as shares "
        "of recorded active-ride samples, not as distance or total ride time. Do not name unmapped codes."
    )