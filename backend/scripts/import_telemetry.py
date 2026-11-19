"""Import the supplied raw telemetry CSV into the local SQLite POC database."""

import argparse
import csv
import re
import sqlite3
from pathlib import Path

from app.core.config import settings


def import_csv(csv_path: Path, database_path: Path) -> int:
    with csv_path.open("r", encoding="utf-8-sig", newline="") as source:
        reader = csv.DictReader(source)
        columns = reader.fieldnames or []
        if not columns or any(not re.fullmatch(r"[A-Za-z_][A-Za-z0-9_]*", name) for name in columns):
            raise ValueError("CSV must have unique, simple column headers.")
        if len(set(columns)) != len(columns):
            raise ValueError("CSV column headers must be unique.")
        if not {"Vehicle_Actual_VIN", "event_timestamp"}.issubset(columns):
            raise ValueError("CSV must contain Vehicle_Actual_VIN and event_timestamp columns.")

        database_path.parent.mkdir(parents=True, exist_ok=True)
        quoted_columns = ", ".join(f'"{name}" TEXT' for name in columns)
        placeholders = ", ".join("?" for _ in columns)
        insert_sql = (
            f'INSERT OR REPLACE INTO vehicle_telemetry ({", ".join(f"\"{name}\"" for name in columns)}) '
            f"VALUES ({placeholders})"
        )
        connection = sqlite3.connect(database_path)
        try:
            connection.execute(f"CREATE TABLE IF NOT EXISTS vehicle_telemetry ({quoted_columns})")
            existing_columns = [row[1] for row in connection.execute("PRAGMA table_info(vehicle_telemetry)")]
            if existing_columns != columns:
                raise ValueError("Existing telemetry table columns differ from the supplied CSV.")
            connection.execute(
                'CREATE UNIQUE INDEX IF NOT EXISTS idx_vehicle_telemetry_vin_time '
                'ON vehicle_telemetry ("Vehicle_Actual_VIN", "event_timestamp")'
            )
            count = 0
            for row in reader:
                connection.execute(insert_sql, [row.get(name) for name in columns])
                count += 1
            connection.commit()
        finally:
            try:
                connection.execute("PRAGMA wal_checkpoint(PASSIVE)")
            except sqlite3.DatabaseError:
                pass
            connection.close()
    return count


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("csv_path", type=Path, help="Path to the telemetry CSV export")
    parser.add_argument(
        "--database",
        type=Path,
        default=settings.telemetry_database,
        help="SQLite database path (defaults to TELEMETRY_DATABASE)",
    )
    arguments = parser.parse_args()
    imported = import_csv(arguments.csv_path, arguments.database)
    print(f"Imported {imported} telemetry rows into {arguments.database}")


if __name__ == "__main__":
    main()