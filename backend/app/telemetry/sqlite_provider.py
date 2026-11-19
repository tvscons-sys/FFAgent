"""SQLite provider for the imported Flying Flea telemetry export."""

import logging
import sqlite3
from contextlib import closing
from pathlib import Path
from typing import Any

from app.core.config import settings
from app.telemetry.sqlite_aggregation import fetch_aggregated_vehicle

logger = logging.getLogger(__name__)


def fetch_vehicle_rows(vin: str, database_path: Path | None = None) -> list[dict[str, Any]]:
    """Fetch all imported telemetry history for one vehicle in timestamp order."""
    path = database_path or settings.telemetry_database
    if not path.is_absolute():
        path = Path.cwd() / path
    if not path.exists():
        raise FileNotFoundError(f"Telemetry database not found: {path}")

    query = """
        SELECT *
        FROM vehicle_telemetry
        WHERE Vehicle_Actual_VIN = ?
        ORDER BY event_timestamp ASC
    """
    logger.info("SQLite telemetry query executing for VIN %s", vin)
    with closing(sqlite3.connect(path)) as connection:
        connection.row_factory = sqlite3.Row
        rows = [dict(row) for row in connection.execute(
            query, (vin,)
        )]
    logger.info("SQLite returned %d telemetry rows for VIN %s", len(rows), vin)
    return rows


def fetch_vehicle_snapshot(vin: str, database_path: Path | None = None) -> dict[str, Any] | None:
    """Execute the single SQLite aggregate query for a vehicle's full history."""
    logger.info("SQLite aggregate telemetry query executing for VIN %s", vin)
    snapshot = fetch_aggregated_vehicle(vin, database_path)
    if snapshot is not None:
        logger.info(
            "SQLite aggregate returned %d source rows for VIN %s",
            snapshot["telemetry_rows_retrieved"],
            vin,
        )
    return snapshot