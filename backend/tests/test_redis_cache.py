from redis.exceptions import RedisError

from app.cache import redis_cache


def test_telemetry_cache_ttl_defaults_to_one_hour():
    assert redis_cache.settings.telemetry_cache_ttl_seconds == 3600


class UnavailableRedis:
    def get(self, _key):
        raise RedisError("Redis is unavailable")

    def setex(self, _key, _ttl, _value):
        raise RedisError("Redis is unavailable")

    def delete(self, _key):
        raise RedisError("Redis is unavailable")


def test_memory_cache_fallback_reuses_snapshot_until_ttl_expires(monkeypatch):
    clock = [100.0]
    monkeypatch.setattr(redis_cache, "get_client", lambda: UnavailableRedis())
    monkeypatch.setattr(redis_cache, "monotonic", lambda: clock[0])
    monkeypatch.setattr(redis_cache, "_memory_cache", {})

    snapshot = {"vehicle_vin": "TESTVIN", "current_soc": 82.0}

    assert redis_cache.get_snapshot("TESTVIN") is None
    assert redis_cache.set_snapshot("TESTVIN", snapshot) is True
    assert redis_cache.get_snapshot("TESTVIN") == snapshot

    clock[0] += redis_cache.settings.telemetry_cache_ttl_seconds + 1
    assert redis_cache.get_snapshot("TESTVIN") is None


def test_delete_snapshot_clears_memory_fallback_when_redis_is_unavailable(monkeypatch):
    clock = [100.0]
    monkeypatch.setattr(redis_cache, "get_client", lambda: UnavailableRedis())
    monkeypatch.setattr(redis_cache, "monotonic", lambda: clock[0])
    monkeypatch.setattr(redis_cache, "_memory_cache", {})
    redis_cache.set_snapshot("TESTVIN", {"current_soc": 82.0})

    assert redis_cache.delete_snapshot("TESTVIN") is False
    assert redis_cache.get_snapshot("TESTVIN") is None