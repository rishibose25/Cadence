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

    def allowed_licensed_hosts(self) -> frozenset[str]:
        return frozenset(
            host.strip().lower()
            for host in self.licensed_allowed_hosts.split(",")
            if host.strip()
        )


@lru_cache
def get_settings() -> Settings:
    return Settings()
