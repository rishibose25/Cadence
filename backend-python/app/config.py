from functools import lru_cache
from pathlib import Path
from pydantic import AliasChoices, Field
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
    service_version: str = "0.1.0"
    contract_version: str = "1.0.0"
    database_url: str | None = None
    redis_url: str | None = None
    log_level: str = "INFO"
    max_music_duration_seconds: int = 720

    # Authorized remote playback provider configuration (set via environment / Secrets store)
    licensed_api_base_url: str | None = None
    licensed_api_token: str | None = Field(default=None, repr=False)
    licensed_allowed_hosts: str = (
        "audio.licensed-catalog.example,cdn.licensed-catalog.example,"
        "api.audius.co,audio-ssl.itunes.apple.com,mzstatic.com"
    )

    # Official YouTube Data API v3 configuration (backend only - never exposed to clients or logs)
    youtube_data_api_key: str | None = Field(
        default=None,
        repr=False,
        validation_alias=AliasChoices(
            "YOUTUBE_DATA_API_KEY",
            "CADENCE_YOUTUBE_DATA_API_KEY",
            "YOUTUBE_API_KEY",
            "CADENCE_YOUTUBE_API_KEY",
        ),
    )
    playback_request_timeout_seconds: float = 8.0
    playback_max_concurrency: int = 8
    playback_rate_limit_per_sec: float = 20.0

    @property
    def youtube_api_base_url(self) -> str:
        """Fixed official YouTube Data API v3 endpoint (never user-configurable)."""
        return "https://youtube.googleapis.com/youtube/v3/"

    def allowed_licensed_hosts(self) -> frozenset[str]:
        return frozenset(
            host.strip().lower()
            for host in self.licensed_allowed_hosts.split(",")
            if host.strip()
        )


@lru_cache
def get_settings() -> Settings:
    return Settings()
