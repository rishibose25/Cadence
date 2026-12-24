"""InnerTube health response schemas (additive to /health and /v1/health)."""

from __future__ import annotations

from datetime import datetime
from pydantic import BaseModel, Field


class InnerTubeHealthBlock(BaseModel):
    """Additive InnerTube health diagnostics reported alongside existing health fields."""

    enabled: bool = True
    library_available: bool = False
    version: str | None = None
    client_name: str = "WEB_REMIX"
    player_client_name: str = "WEB_REMIX"
    fallback_to_ytdlp: bool = True
    total_calls: int = 0
    cache_hits: int = 0
    singleflight_hits: int = 0
    timeouts: int = 0
    errors: int = 0
    cipher_protected_count: int = 0
    last_search_at: datetime | None = None
    last_resolve_at: datetime | None = None
    cache: dict[str, int] = Field(default_factory=dict)
