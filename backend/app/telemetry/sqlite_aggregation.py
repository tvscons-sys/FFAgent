"""SQLite equivalent of the vehicle-history aggregation query."""

from __future__ import annotations

import json
import logging
import sqlite3
from contextlib import closing
from datetime import datetime, timedelta
from pathlib import Path
from typing import Any

from app.core.config import settings

logger = logging.getLogger(__name__)

RIDE_MODE_LEVEL_3_NAMES = {
    7: "ECO",
    8: "RAIN",
    9: "TOUR",
    10: "CUSTOM",
    11: "LIMP HOME",
    12: "REVERSE",
    13: "CRAWL",
    14: "SPORT",
    16: "OFFROAD",
}

RIDE_MODE_LEVEL_3_NAMES = {
    7: "ECO",
    8: "RAIN",
    9: "TOUR",
    10: "CUSTOM",
    11: "LIMP HOME",
    12: "REVERSE",
    13: "CRAWL",
    14: "SPORT",
    16: "OFFROAD",
}
_MODE_CASE = "CASE mode_code " + " ".join(
    f"WHEN {code} THEN '{name}'" for code, name in RIDE_MODE_LEVEL_3_NAMES.items()
) + " ELSE 'OTHER' END"


def _quote_identifier(name: str) -> str:
    return '"' + name.replace('"', '""') + '"'


def _latest_values_expression(columns: list[str]) -> str:
    fields = [name for name in columns if name != "Vehicle_Actual_VIN"]
    args = []
    for name in fields:
        quoted = _quote_identifier(name)
        args.extend((
            "'" + name.replace("'", "''") + "'",
            f"(SELECT v.{quoted} FROM vehicle_telemetry AS v "
            f"WHERE v.Vehicle_Actual_VIN = p.vin "
            f"AND NULLIF(TRIM(CAST(v.{quoted} AS TEXT)), '') IS NOT NULL "
            "ORDER BY v.event_timestamp DESC LIMIT 1)",
        ))
    return "json_object(" + ", ".join(args) + ")"


def build_aggregate_query(columns: list[str]) -> str:
    latest_values = _latest_values_expression(columns)
    mode_case = _MODE_CASE
    return f"""
        WITH
        params AS (SELECT ? AS vin),
        base AS MATERIALIZED (
            SELECT
                t.event_timestamp AS time,
                unixepoch(substr(t.event_timestamp, 1, 19)) AS unix_time,
                CAST(NULLIF(TRIM(CAST(t.Ride_mode AS TEXT)), '') AS REAL) AS ride_mode_raw,
                CAST(NULLIF(TRIM(CAST(t.Vehicle_Mode_L1 AS TEXT)), '') AS REAL) AS vehicle_mode_raw,
                CAST(NULLIF(TRIM(CAST(t.Live_Odo AS TEXT)), '') AS REAL) AS live_odo_raw,
                CAST(NULLIF(TRIM(CAST(t.Speed AS TEXT)), '') AS REAL) AS raw_speed,
                CAST(NULLIF(TRIM(CAST(t.Display_SoC AS TEXT)), '') AS REAL) AS display_soc_raw,
                CAST(NULLIF(TRIM(CAST(t.Batt_Pack_SoC AS TEXT)), '') AS REAL) AS batt_pack_soc_raw,
                CAST(NULLIF(TRIM(CAST(t.Chrgr_Output_DC_Curr AS TEXT)), '') AS REAL) AS charge_current_raw,
                CAST(NULLIF(TRIM(CAST(t.Chrgr_Mode AS TEXT)), '') AS REAL) AS charge_mode_raw,
                CAST(NULLIF(TRIM(CAST(t.Chrgr_Plugin AS TEXT)), '') AS REAL) AS charger_plugin_raw,
                CAST(NULLIF(TRIM(CAST(t.Cruise_Control_Sts AS TEXT)), '') AS REAL) AS cruise_control_raw
            FROM vehicle_telemetry AS t
            JOIN params AS p ON t.Vehicle_Actual_VIN = p.vin
        ),
        latest AS (
            SELECT {latest_values} AS latest_values
            FROM params AS p
        ),
        fill_groups AS (
            SELECT base.*,
                COUNT(live_odo_raw) OVER (ORDER BY time ROWS UNBOUNDED PRECEDING) AS odo_group,
                COUNT(ride_mode_raw) OVER (ORDER BY time ROWS UNBOUNDED PRECEDING) AS ride_mode_group,
                COUNT(vehicle_mode_raw) OVER (ORDER BY time ROWS UNBOUNDED PRECEDING) AS vehicle_mode_group,
                COUNT(charge_current_raw) OVER (ORDER BY time ROWS UNBOUNDED PRECEDING) AS current_group,
                COUNT(charge_mode_raw) OVER (ORDER BY time ROWS UNBOUNDED PRECEDING) AS charge_mode_group,
                COUNT(charger_plugin_raw) OVER (ORDER BY time ROWS UNBOUNDED PRECEDING) AS plugin_group
            FROM base
        ),
        filled AS (
            SELECT fill_groups.*,
                MAX(live_odo_raw) OVER (PARTITION BY odo_group) AS live_odo,
                MAX(ride_mode_raw) OVER (PARTITION BY ride_mode_group) AS ride_mode,
                MAX(vehicle_mode_raw) OVER (PARTITION BY vehicle_mode_group) AS vehicle_mode,
                MAX(charge_current_raw) OVER (PARTITION BY current_group) AS charge_current,
                MAX(charge_mode_raw) OVER (PARTITION BY charge_mode_group) AS charge_mode,
                MAX(charger_plugin_raw) OVER (PARTITION BY plugin_group) AS charger_plugin
            FROM fill_groups
        ),
        activity AS (
            SELECT filled.*,
                CASE WHEN vehicle_mode = 4 AND ride_mode IN (7,8,9,10,11,12,13,14,16)
                    THEN 1 ELSE 0 END AS is_active_raw,
                CASE WHEN live_odo < LAG(live_odo) OVER (ORDER BY time)
                    THEN 1 ELSE 0 END AS odo_reset
            FROM filled
        ),
        smoothed AS (
            SELECT activity.*,
                MAX(is_active_raw) OVER (
                    ORDER BY unix_time RANGE BETWEEN 120 PRECEDING AND 120 FOLLOWING
                ) AS is_active_smoothed
            FROM activity
        ),
        ride_previous AS (
            SELECT smoothed.*,
                LAG(is_active_smoothed) OVER (ORDER BY time) AS previous_active
            FROM smoothed
        ),
        ride_segmented AS (
            SELECT ride_previous.*,
                SUM(CASE WHEN is_active_smoothed = 1
                    AND (COALESCE(previous_active, 0) = 0 OR odo_reset = 1)
                    THEN 1 ELSE 0 END) OVER (ORDER BY time) AS segment_id
            FROM ride_previous
        ),
        ride_samples AS (
            SELECT * FROM ride_segmented WHERE is_active_smoothed = 1
        ),
        ride_deltas AS (
            SELECT ride_samples.*,
                LAG(live_odo) OVER (PARTITION BY segment_id ORDER BY time) AS previous_odo
            FROM ride_samples
        ),
        ride_soc_ranked AS (
            SELECT segment_id, display_soc_raw,
                ROW_NUMBER() OVER (PARTITION BY segment_id ORDER BY time) AS first_soc_rank,
                ROW_NUMBER() OVER (PARTITION BY segment_id ORDER BY time DESC) AS last_soc_rank
            FROM ride_deltas
            WHERE is_active_raw = 1 AND display_soc_raw IS NOT NULL
        ),
        ride_soc AS (
            SELECT segment_id,
                MAX(CASE WHEN first_soc_rank = 1 THEN display_soc_raw END) AS soc_start,
                MAX(CASE WHEN last_soc_rank = 1 THEN display_soc_raw END) AS soc_end
            FROM ride_soc_ranked GROUP BY segment_id
        ),
        ride_stats AS (
            SELECT d.segment_id,
                MIN(CASE WHEN d.is_active_raw = 1 THEN d.live_odo END) AS start_odo,
                MAX(CASE WHEN d.is_active_raw = 1 THEN d.live_odo END) AS end_odo,
                ROUND(AVG(CASE WHEN d.is_active_raw = 1 AND d.raw_speed < 150 THEN d.raw_speed END), 1) AS avg_speed,
                ROUND(MAX(CASE WHEN d.is_active_raw = 1 AND d.raw_speed < 150 THEN d.raw_speed END), 1) AS top_speed,
                MAX(CASE WHEN d.is_active_raw = 1 THEN d.unix_time END)
                  - MIN(CASE WHEN d.is_active_raw = 1 THEN d.unix_time END) AS duration_seconds
            FROM ride_deltas AS d GROUP BY d.segment_id
        ),
        valid_rides AS (
            SELECT r.*, s.soc_start, s.soc_end, r.end_odo - r.start_odo AS distance_km
            FROM ride_stats AS r
            LEFT JOIN ride_soc AS s USING (segment_id)
            WHERE r.end_odo - r.start_odo >= 0.1
        ),
        ride_summary AS (
            SELECT COUNT(*) AS rides,
                ROUND(COALESCE(SUM(distance_km), 0), 2) AS distance_km,
                ROUND(AVG(avg_speed), 1) AS avg_speed,
                ROUND(MAX(top_speed), 1) AS top_speed,
                COALESCE(SUM(duration_seconds), 0) AS ride_duration_seconds,
                ROUND(SUM(COALESCE(soc_start - soc_end, 0)), 1) AS soc_consumed
            FROM valid_rides
        ),
        mode_counts AS (
            SELECT d.ride_mode AS mode_code, COUNT(*) AS samples,
                ROUND(SUM(MAX(0, COALESCE(d.live_odo - d.previous_odo, 0))), 2) AS distance_km
            FROM ride_deltas AS d
            JOIN valid_rides AS r USING (segment_id)
            WHERE d.is_active_raw = 1 AND d.ride_mode IN (7,8,9,10,11,12,13,14,16)
            GROUP BY d.ride_mode
        ),
        mode_totals AS (
            SELECT COALESCE(SUM(samples), 0) AS total_samples FROM mode_counts
        ),
        mode_json AS (
            SELECT
                COALESCE((SELECT json_group_object(CAST(mode_code AS TEXT), samples) FROM mode_counts), '{{}}')
                    AS active_ride_mode_counts,
                COALESCE((SELECT json_group_array(json_object(
                    'code', mode_code,
                    'name', {mode_case},
                    'samples', samples,
                    'sample_share_percent', ROUND(samples * 100.0 / NULLIF((SELECT total_samples FROM mode_totals), 0), 1),
                    'distance_km', distance_km
                )) FROM (SELECT * FROM mode_counts ORDER BY samples DESC)), '[]') AS ride_mode_summary,
                COALESCE((SELECT json_group_object({mode_case}, distance_km) FROM mode_counts), '{{}}')
                    AS mode_distance_km,
                (SELECT total_samples FROM mode_totals) AS active_ride_mode_samples
        ),
        daily_distance AS (
            SELECT date(substr(time, 1, 19), '+5 hours', '+30 minutes') AS ride_date,
                SUM(MAX(0, COALESCE(live_odo - previous_odo, 0))) AS distance_km
            FROM ride_deltas
            WHERE vehicle_mode = 4
            GROUP BY date(substr(time, 1, 19), '+5 hours', '+30 minutes')
        ),
        daily_ride_summary AS (
            SELECT COUNT(CASE WHEN distance_km >= 0.2 THEN 1 END) AS days_ridden,
                ROUND(COALESCE(MAX(distance_km), 0), 2) AS most_km_single_day,
                ROUND(COALESCE(SUM(distance_km), 0), 2) AS total_km,
                ROUND(AVG(CASE WHEN distance_km >= 0.2 THEN distance_km END), 2) AS average_km_per_day
            FROM daily_distance
        ),
        cruise_summary AS (
            SELECT ROUND(COALESCE(SUM(CASE WHEN cruise_control_raw = 1 AND is_active_raw = 1
                THEN MAX(0, COALESCE(live_odo - previous_odo, 0)) ELSE 0 END), 0), 1) AS cruise_control_km
            FROM ride_deltas
        ),
        charge_prior AS (
            SELECT filled.*,
                CASE WHEN vehicle_mode = 5 THEN 1 ELSE 0 END AS is_charging,
                LAG(CASE WHEN vehicle_mode = 5 THEN 1 ELSE 0 END) OVER (ORDER BY time) AS previous_charging,
                LAG(unix_time) OVER (ORDER BY time) AS previous_unix_time
            FROM filled
        ),
        charge_boundaries AS (
            SELECT charge_prior.*,
                CASE WHEN is_charging = 1 AND COALESCE(previous_charging, 0) = 0
                    THEN 1 ELSE 0 END AS starts_charge_session
            FROM charge_prior
        ),
        charge_tagged AS (
            SELECT charge_boundaries.*,
                SUM(starts_charge_session) OVER (ORDER BY time) AS charge_session_id
            FROM charge_boundaries
        ),
        charge_values AS (
            SELECT charge_tagged.*,
                COALESCE(batt_pack_soc_raw, display_soc_raw) AS session_soc
            FROM charge_tagged
            WHERE is_charging = 1 AND charge_session_id > 0
        ),
        charge_ranked AS (
            SELECT charge_values.*,
                ROW_NUMBER() OVER (
                    PARTITION BY charge_session_id ORDER BY session_soc IS NULL, time
                ) AS first_rank,
                ROW_NUMBER() OVER (
                    PARTITION BY charge_session_id ORDER BY session_soc IS NULL, time DESC
                ) AS last_rank
            FROM charge_values
        ),
        charge_stats AS (
            SELECT charge_session_id,
                MIN(time) AS start_time,
                MAX(time) AS end_time,
                MIN(unix_time) AS start_unix,
                MAX(unix_time) AS end_unix,
                MAX(CASE WHEN first_rank = 1 THEN session_soc END) AS soc_start,
                MAX(CASE WHEN last_rank = 1 THEN session_soc END) AS soc_end,
                AVG(charge_current) AS average_current,
                AVG(charge_mode) AS average_charge_mode,
                COUNT(*) AS samples
            FROM charge_ranked GROUP BY charge_session_id
        ),
        valid_charges AS (
            SELECT *, end_unix - start_unix AS duration_seconds
            FROM charge_stats WHERE end_unix - start_unix >= 120
        ),
        charge_ranked_sessions AS (
            SELECT valid_charges.*,
                CASE WHEN average_current > 15 OR average_charge_mode = 3 THEN 'rapid'
                     WHEN average_current BETWEEN 5 AND 15 OR average_charge_mode = 2 THEN 'standard'
                     ELSE 'trickle' END AS charge_type,
                ROW_NUMBER() OVER (ORDER BY end_unix DESC) AS recency_rank
            FROM valid_charges
        ),
        charge_summary AS (
            SELECT COUNT(*) AS total_charge_sessions,
                COALESCE(SUM(duration_seconds), 0) AS charge_duration_seconds,
                ROUND(COALESCE(SUM(soc_end - soc_start), 0), 1) AS total_soc_charged,
                COALESCE((SELECT json_group_array(json_object(
                    'start_timestamp', strftime('%Y-%m-%d %H:%M:%S', substr(start_time, 1, 19), '+5 hours', '+30 minutes') || ' IST',
                    'end_timestamp', strftime('%Y-%m-%d %H:%M:%S', substr(end_time, 1, 19), '+5 hours', '+30 minutes') || ' IST',
                    'duration_minutes', ROUND(duration_seconds / 60.0, 1),
                    'soc_start', soc_start,
                    'soc_end', soc_end,
                    'soc_gain_percentage_points', ROUND(soc_end - soc_start, 1),
                    'sample_count', samples
                )) FROM (SELECT * FROM valid_charges ORDER BY start_unix)), '[]') AS charging_sessions
            FROM valid_charges
        ),
        charge_daily AS (
            SELECT date(substr(start_time, 1, 19), '+5 hours', '+30 minutes') AS charge_date,
                COUNT(*) AS sessions,
                ROUND(SUM(duration_seconds) / 3600.0, 2) AS charge_hours
            FROM valid_charges GROUP BY charge_date
        ),
        charge_daily_json AS (
            SELECT COALESCE(json_group_array(json_object(
                'date', charge_date, 'sessions', sessions, 'charge_hours', charge_hours
            )), '[]') AS daily_charge_summary
            FROM (SELECT * FROM charge_daily ORDER BY charge_date)
        ),
        pattern_fill_groups AS (
            SELECT time, unix_time,
                COALESCE(batt_pack_soc_raw, display_soc_raw) AS raw_soc,
                charge_current_raw, charge_mode_raw, charger_plugin_raw,
                COUNT(COALESCE(batt_pack_soc_raw, display_soc_raw))
                    OVER (ORDER BY time ROWS UNBOUNDED PRECEDING) AS soc_group,
                COUNT(charge_current_raw)
                    OVER (ORDER BY time ROWS UNBOUNDED PRECEDING) AS current_group,
                COUNT(charge_mode_raw)
                    OVER (ORDER BY time ROWS UNBOUNDED PRECEDING) AS mode_group
            FROM base
        ),
        pattern_filled AS (
            SELECT pattern_fill_groups.*,
                MAX(raw_soc) OVER (PARTITION BY soc_group) AS session_soc,
                MAX(charge_current_raw) OVER (PARTITION BY current_group) AS charge_current,
                MAX(charge_mode_raw) OVER (PARTITION BY mode_group) AS charge_mode,
                CASE WHEN charger_plugin_raw = 1 OR COALESCE(charge_current_raw, 0) > 0.1
                    THEN 1 ELSE 0 END AS is_charging_raw
            FROM pattern_fill_groups
        ),
        pattern_smoothed AS (
            SELECT pattern_filled.*,
                MAX(is_charging_raw) OVER (
                    ORDER BY unix_time RANGE BETWEEN 120 PRECEDING AND 120 FOLLOWING
                ) AS is_charging_smoothed
            FROM pattern_filled
        ),
        pattern_previous AS (
            SELECT pattern_smoothed.*,
                LAG(is_charging_smoothed) OVER (ORDER BY time) AS previous_charging_smoothed
            FROM pattern_smoothed
        ),
        pattern_tagged AS (
            SELECT pattern_previous.*,
                SUM(CASE WHEN is_charging_smoothed != COALESCE(previous_charging_smoothed, 0)
                    THEN 1 ELSE 0 END) OVER (ORDER BY time) AS pattern_session_id
            FROM pattern_previous
        ),
        pattern_charge_rows AS (
            SELECT * FROM pattern_tagged WHERE is_charging_smoothed = 1
        ),
        pattern_soc_ranked AS (
            SELECT pattern_charge_rows.*,
                ROW_NUMBER() OVER (
                    PARTITION BY pattern_session_id ORDER BY session_soc IS NULL, time
                ) AS first_soc_rank
            FROM pattern_charge_rows
        ),
        pattern_sessions AS (
            SELECT pattern_session_id,
                MIN(time) AS start_time,
                MAX(time) AS end_time,
                MIN(unix_time) AS start_unix,
                MAX(unix_time) AS end_unix,
                MAX(CASE WHEN first_soc_rank = 1 THEN session_soc END) AS soc_start,
                AVG(charge_current) AS average_current,
                AVG(charge_mode) AS average_charge_mode
            FROM pattern_soc_ranked
            GROUP BY pattern_session_id
            HAVING MAX(unix_time) - MIN(unix_time) >= 60
        ),
        pattern_classified AS (
            SELECT pattern_sessions.*,
                CASE WHEN average_current > 15 OR average_charge_mode = 3 THEN 'rapid'
                     WHEN average_current BETWEEN 5 AND 15 OR average_charge_mode = 2 THEN 'standard'
                     ELSE 'trickle' END AS charge_type,
                ROW_NUMBER() OVER (ORDER BY start_unix DESC) AS recency_rank
            FROM pattern_sessions
        ),
        charge_pattern_summary AS (
            SELECT COUNT(*) AS evaluated_charge_sessions,
                SUM(CASE WHEN soc_start < 20 THEN 1 ELSE 0 END) AS charged_below_20,
                SUM(CASE WHEN soc_start BETWEEN 20 AND 80 THEN 1 ELSE 0 END) AS charged_20_to_80,
                SUM(CASE WHEN soc_start > 80 THEN 1 ELSE 0 END) AS charged_above_80,
                SUM(CASE WHEN charge_type = 'rapid' THEN 1 ELSE 0 END) AS rapid_charges,
                SUM(CASE WHEN charge_type = 'standard' THEN 1 ELSE 0 END) AS standard_charges,
                SUM(CASE WHEN charge_type = 'trickle' THEN 1 ELSE 0 END) AS trickle_charges
            FROM pattern_classified WHERE recency_rank <= 30
        ),
        soc_ranked AS (
            SELECT display_soc_raw,
                ROW_NUMBER() OVER (ORDER BY time) AS first_rank,
                ROW_NUMBER() OVER (ORDER BY time DESC) AS last_rank
            FROM base WHERE display_soc_raw IS NOT NULL
        ),
        soc_summary AS (
            SELECT COUNT(*) AS observation_count,
                MAX(CASE WHEN first_rank = 1 THEN display_soc_raw END) AS recorded_start,
                MAX(CASE WHEN last_rank = 1 THEN display_soc_raw END) AS recorded_end,
                MIN(display_soc_raw) AS recorded_min,
                MAX(display_soc_raw) AS recorded_max
            FROM soc_ranked
        )
        SELECT
            (SELECT latest_values FROM latest) AS latest_values,
            (SELECT COUNT(*) FROM base) AS telemetry_rows_retrieved,
            (SELECT MIN(time) FROM base) AS telemetry_window_start,
            (SELECT MAX(time) FROM base) AS telemetry_window_end,
            (SELECT observation_count FROM soc_summary) AS soc_observation_count,
            (SELECT recorded_start FROM soc_summary) AS soc_recorded_start,
            (SELECT recorded_end FROM soc_summary) AS soc_recorded_end,
            (SELECT recorded_min FROM soc_summary) AS soc_recorded_min,
            (SELECT recorded_max FROM soc_summary) AS soc_recorded_max,
            ROUND((SELECT recorded_end - recorded_start FROM soc_summary), 1) AS soc_recorded_change,
            (SELECT rides FROM ride_summary) AS rides,
            (SELECT distance_km FROM ride_summary) AS distance_km,
            (SELECT avg_speed FROM ride_summary) AS avg_speed,
            (SELECT top_speed FROM ride_summary) AS top_speed,
            (SELECT ride_duration_seconds FROM ride_summary) AS ride_duration_seconds,
            (SELECT soc_consumed FROM ride_summary) AS soc_consumed,
            (SELECT active_ride_mode_counts FROM mode_json) AS active_ride_mode_counts,
            (SELECT active_ride_mode_samples FROM mode_json) AS active_ride_mode_samples,
            (SELECT ride_mode_summary FROM mode_json) AS ride_mode_summary,
            (SELECT mode_distance_km FROM mode_json) AS mode_distance_km,
            (SELECT days_ridden FROM daily_ride_summary) AS no_of_days_ridden,
            (SELECT most_km_single_day FROM daily_ride_summary) AS most_km_single_day,
            (SELECT total_km FROM daily_ride_summary) AS total_km,
            (SELECT average_km_per_day FROM daily_ride_summary) AS average_km_per_day,
            (SELECT cruise_control_km FROM cruise_summary) AS cruise_control_km,
            (SELECT total_charge_sessions FROM charge_summary) AS total_charge_sessions,
            (SELECT charge_duration_seconds FROM charge_summary) AS charge_duration_seconds,
            (SELECT total_soc_charged FROM charge_summary) AS total_soc_charged,
            (SELECT charging_sessions FROM charge_summary) AS charging_sessions,
            (SELECT daily_charge_summary FROM charge_daily_json) AS daily_charge_summary,
            (SELECT evaluated_charge_sessions FROM charge_pattern_summary) AS evaluated_charge_sessions,
            (SELECT charged_below_20 FROM charge_pattern_summary) AS charged_below_20,
            (SELECT charged_20_to_80 FROM charge_pattern_summary) AS charged_20_to_80,
            (SELECT charged_above_80 FROM charge_pattern_summary) AS charged_above_80,
            (SELECT rapid_charges FROM charge_pattern_summary) AS rapid_charges,
            (SELECT standard_charges FROM charge_pattern_summary) AS standard_charges,
            (SELECT trickle_charges FROM charge_pattern_summary) AS trickle_charges
    """


def fetch_aggregated_vehicle(
    vin: str,
    database_path: Path | None = None,
) -> dict[str, Any] | None:
    path = database_path or settings.telemetry_database
    if not path.is_absolute():
        path = Path.cwd() / path
    if not path.exists():
        raise FileNotFoundError(f"Telemetry database not found: {path}")

    with closing(sqlite3.connect(path)) as connection:
        columns = [
            row[1]
            for row in connection.execute("PRAGMA table_info(vehicle_telemetry)")
        ]
        if not columns:
            raise LookupError("Telemetry table is empty or missing.")
        query = build_aggregate_query(columns)
        connection.row_factory = sqlite3.Row
        row = connection.execute(query, (vin,)).fetchone()

    if row is None or not row["telemetry_rows_retrieved"]:
        logger.info("SQLite aggregate query found no telemetry for VIN %s", vin)
        return None

    aggregate = dict(row)
    latest_values = json.loads(aggregate.pop("latest_values") or "{}")
    snapshot: dict[str, Any] = {
        "vehicle_vin": vin,
        "data_source": "SQLite POC export (static; not live CBP telemetry)",
        **{
            name: _normalize_latest_value(value)
            for name, value in latest_values.items()
        },
    }
    snapshot.update(aggregate)
    snapshot["system_id"] = latest_values.get("system_id")
    snapshot["event_timestamp"] = snapshot.get("telemetry_window_end")
    snapshot["telemetry_window_start_ist"] = _to_ist(snapshot.get("telemetry_window_start"))
    snapshot["telemetry_window_end_ist"] = _to_ist(snapshot.get("telemetry_window_end"))
    snapshot["current_soc"] = snapshot.get("Display_SoC")
    snapshot["current_battery_soc"] = snapshot.get("Batt_Pack_SoC")
    snapshot["current_odo"] = snapshot.get("Odometer")
    snapshot["front_tyre_pressure"] = snapshot.get("TPMS_Front")
    snapshot["rear_tyre_pressure"] = snapshot.get("TPMS_Rear")
    snapshot["telemetry_columns_retrieved"] = len(columns)

    json_defaults = {
        "active_ride_mode_counts": "{}",
        "mode_distance_km": "{}",
        "ride_mode_summary": "[]",
        "charging_sessions": "[]",
        "daily_charge_summary": "[]",
    }
    for name, default in json_defaults.items():
        snapshot[name] = json.loads(snapshot.get(name) or default)

    snapshot["total_charge_sessions"] = snapshot["total_charge_sessions"] or 0
    snapshot["active_ride_mode_samples"] = snapshot["active_ride_mode_samples"] or 0
    snapshot["ride_mode"] = latest_values.get("Ride_mode")
    snapshot["total_km"] = snapshot.get("total_km") or 0.0
    duration_seconds = int(snapshot.get("charge_duration_seconds") or 0)
    hours, remainder = divmod(duration_seconds, 3600)
    minutes, seconds = divmod(remainder, 60)
    snapshot["charge_duration"] = f"{hours:02d}:{minutes:02d}:{seconds:02d}"
    return snapshot


def _normalize_latest_value(value: Any) -> Any:
    if value is None:
        return None
    try:
        number = float(value)
    except (TypeError, ValueError):
        return value
    return number if number.is_integer() is False else int(number)


def _to_ist(value: str | None) -> str | None:
    if value is None:
        return None
    parsed = datetime.strptime(value[:19], "%Y-%m-%d %H:%M:%S")
    return (parsed + timedelta(hours=5, minutes=30)).strftime("%Y-%m-%d %H:%M:%S IST")