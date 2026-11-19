"""Redis JSON cache for complete vehicle snapshots."""

import json
import logging
from threading import Lock
from time import monotonic
from typing import Any

from redis import Redis
from redis.exceptions import RedisError

from app.core.config import settings

logger = logging.getLogger(__name__)
_client: Redis | None = None
_memory_cache: dict[str, tuple[float, dict[str, Any]]] = {}
_memory_lock = Lock()


def get_client() -> Redis:
    global _client
    if _client is None:
        _client = Redis.from_url(settings.redis_url, decode_responses=True)
    return _client


def _get_memory_snapshot(key: str) -> dict[str, Any] | None:
    now = monotonic()
    with _memory_lock:
        cached = _memory_cache.get(key)
        if cached is not None and cached[0] > now:
            logger.info("IN-MEMORY CACHE HIT %s", key)
            return json.loads(json.dumps(cached[1]))
        if cached is not None:
            _memory_cache.pop(key, None)
    logger.info("IN-MEMORY CACHE MISS %s", key)
    return None


def get_snapshot(vin: str) -> dict[str, Any] | None:
    key = f"vehicle:aggregate-v2:{vin}"
    try:
        value = get_client().get(key)
    except RedisError as error:
        logger.warning("Redis unavailable while reading %s: %s", key, error)
        return _get_memory_snapshot(key)
    if value is None:
        logger.info("Redis CACHE MISS %s", key)
        return _get_memory_snapshot(key)
    logger.info("Redis CACHE HIT %s", key)
    return json.loads(value)


def set_snapshot(vin: str, snapshot: dict[str, Any]) -> bool:
    key = f"vehicle:aggregate-v2:{vin}"
    try:
        serialized = json.dumps(snapshot)
        memory_snapshot = json.loads(serialized)
    except (TypeError, ValueError) as error:
        logger.warning("Could not serialize snapshot for %s: %s", key, error)
        return False

    now = monotonic()
    ttl = settings.telemetry_cache_ttl_seconds
    with _memory_lock:
        expired_keys = [cache_key for cache_key, (expiry, _) in _memory_cache.items() if expiry <= now]
        for cache_key in expired_keys:
            _memory_cache.pop(cache_key, None)
        _memory_cache[key] = (now + ttl, memory_snapshot)

    try:
        get_client().setex(key, ttl, serialized)
    except RedisError as error:
        logger.warning("Redis cache write failed for %s: %s; using in-memory cache", key, error)
        logger.info("IN-MEMORY snapshot cached for %s (TTL %d seconds)", key, ttl)
        return True
    logger.info("Redis snapshot cached for %s (TTL %d seconds)", key, ttl)
    return True


def delete_snapshot(vin: str) -> bool:
    key = f"vehicle:aggregate-v2:{vin}"
    with _memory_lock:
        _memory_cache.pop(key, None)
    try:
        get_client().delete(key)
    except RedisError as error:
        logger.warning("Redis cache refresh could not clear %s: %s", key, error)
        return False
    return True