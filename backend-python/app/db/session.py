import json
import logging
from typing import Any

import redis.asyncio as aioredis
from sqlalchemy.ext.asyncio import AsyncEngine, AsyncSession, async_sessionmaker, create_async_engine

from app.config import Settings

logger = logging.getLogger(__name__)


class BackendStorage:
    """Lifecycle holder for optional PostgreSQL (SQLAlchemy) and Redis clients."""

    def __init__(self, settings: Settings) -> None:
        self.settings = settings
        self.engine: AsyncEngine | None = None
        self.session_factory: async_sessionmaker[AsyncSession] | None = None
        self.redis: aioredis.Redis | None = None

        if settings.database_url:
            self.engine = create_async_engine(settings.database_url, pool_pre_ping=True)
            self.session_factory = async_sessionmaker(self.engine, expire_on_commit=False)

        if settings.redis_url:
            self.redis = aioredis.from_url(
                settings.redis_url,
                encoding="utf-8",
                decode_responses=True,
            )

    @property
    def database_configured(self) -> bool:
        return bool(self.settings.database_url)

    @property
    def redis_configured(self) -> bool:
        return bool(self.settings.redis_url)

    async def cache_get_json(self, key: str) -> dict[str, Any] | None:
        if self.redis is None:
            return None
        try:
            raw = await self.redis.get(key)
            if not raw:
                return None
            return json.loads(raw)
        except Exception as exc:  # pragma: no cover - defensive fallback
            logger.debug("Redis cache read skipped (%s): %s", key, exc)
            return None

    async def cache_set_json(
        self,
        key: str,
        payload: dict[str, Any],
        ttl_seconds: int = 300,
    ) -> None:
        if self.redis is None:
            return
        try:
            await self.redis.set(key, json.dumps(payload), ex=ttl_seconds)
        except Exception as exc:  # pragma: no cover - defensive fallback
            logger.debug("Redis cache write skipped (%s): %s", key, exc)

    async def close(self) -> None:
        if self.redis is not None:
            await self.redis.aclose()
        if self.engine is not None:
            await self.engine.dispose()
