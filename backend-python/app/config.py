from functools import lru_cache
from pathlib import Path
from pydantic import Field
from pydantic_settings import BaseSettings, SettingsConfigDict

_ROOT_ENV_FILE = Path(__file__).resolve().parents[2] / ".env"


class Settings(BaseSettings):
    model_config = SettingsConfigDict(
        env_prefix="CADENCE_",
        env_file=(str(_ROOT_ENV_FILE), ".env"),
        extra="ignore",
    )

    env: str = "development"
    service_name: str = "cadence-backend"
    service_version: str = "0.2.0"
    contract_version: str = "1.0.0"
    database_url: str | None = None
    redis_url: str | None = None
    log_level: str = "INFO"
    max_music_duration_seconds: int = 720

    # Authorized remote playback provider configuration (set via environment / secret manager)
    licensed_api_base_url: str | None = None
    licensed_api_token: str | None = Field(default=None, repr=False)
    licensed_allowed_hosts: str = (
        "audio.licensed-catalog.example,cdn.licensed-catalog.example"
    )
    cors_allowed_origins: str = ""

    playback_request_timeout_seconds: float = 8.0
    playback_max_concurrency: int = 8
    playback_rate_limit_per_sec: float = 20.0

    # Official YouTube Data API v3 metadata-only backbone (Python server only; never shipped in APK)
    data_api_enabled: bool = True
    youtube_data_api_key: str | None = Field(default=None, repr=False)
    youtube_data_api_base_url: str = "https://youtube.googleapis.com/youtube/v3"
    search_primary: str = "innertube"  # "innertube" | "data_api"

    # Config-driven QuotaManager budgets (reset daily at midnight Pacific Time)
    data_api_search_daily_budget: int = Field(default=100, ge=0)
    data_api_search_user_reserve_ratio: float = Field(default=0.80, ge=0.0, le=1.0)
    data_api_search_unit_cost: int = Field(default=1, ge=1)
    data_api_general_daily_budget: int = Field(default=10000, ge=0)
    data_api_podcast_job_reserve_ratio: float = Field(default=0.15, ge=0.0, le=1.0)
    data_api_cache_ttl_seconds: int = Field(default=21600, ge=60, le=2592000)
    data_api_stale_max_age_seconds: int = Field(default=2592000, ge=3600, le=2592000)
    data_api_request_timeout_seconds: float = Field(default=8.0, ge=1.0, le=30.0)
    data_api_max_retries: int = Field(default=2, ge=0, le=5)
    data_api_forbidden_cooldown_seconds: int = Field(default=900, ge=60)

    def allowed_licensed_hosts(self) -> frozenset[str]:
        return frozenset(
            host.strip().lower()
            for host in self.licensed_allowed_hosts.split(",")
            if host.strip()
        )

    def normalized_search_primary(self) -> str:
        val = (self.search_primary or "innertube").strip().lower()
        return val if val in {"innertube", "data_api"} else "innertube"


@lru_cache
def get_settings() -> Settings:
    return Settings()
