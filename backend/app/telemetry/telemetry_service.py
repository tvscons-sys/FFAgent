"""Cached access to complete vehicle-history aggregates."""

import logging
from typing import Any, Protocol

from app.cache import redis_cache
from app.core.config import settings
from app.telemetry import sqlite_provider

logger = logging.getLogger(__name__)


class TelemetryProvider(Protocol):
    def fetch_vehicle_snapshot(self, vin: str) -> dict[str, Any] | None: ...


class SQLiteTelemetryProvider:
    """SQLite implementation; replace with CBP without changing chat logic."""

    def fetch_vehicle_snapshot(self, vin: str) -> dict[str, Any] | None:
        return sqlite_provider.fetch_vehicle_snapshot(vin)


def get_vehicle_snapshot(
    vin: str | None = None,
    *,
    refresh: bool = False,
    provider: TelemetryProvider | None = None,
) -> dict[str, Any]:
    selected_vin = vin or settings.telemetry_default_vin
    if not refresh:
        cached = redis_cache.get_snapshot(selected_vin)
        if cached is not None:
            return cached
    else:
        logger.info("Explicit telemetry CACHE REFRESH requested for VIN %s", selected_vin)
        redis_cache.delete_snapshot(selected_vin)

    source = provider or SQLiteTelemetryProvider()
    snapshot = source.fetch_vehicle_snapshot(selected_vin)
    if snapshot is None:
        raise LookupError(f"No telemetry found for VIN {selected_vin}.")
    logger.info(
        "SQLite aggregate query returned %d rows and %d columns for VIN %s as_of=%s",
        snapshot["telemetry_rows_retrieved"],
        snapshot["telemetry_columns_retrieved"],
        selected_vin,
        snapshot["event_timestamp"],
    )
    redis_cache.set_snapshot(selected_vin, snapshot)
    return snapshot