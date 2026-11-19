"""POC operations for refreshing the cached vehicle snapshot."""

from fastapi import APIRouter, HTTPException

from app.telemetry.telemetry_service import get_vehicle_snapshot

router = APIRouter()


@router.post("/telemetry/{vin}/refresh")
def refresh_vehicle_snapshot(vin: str) -> dict:
    try:
        return get_vehicle_snapshot(vin, refresh=True)
    except LookupError as error:
        raise HTTPException(status_code=404, detail=str(error)) from error