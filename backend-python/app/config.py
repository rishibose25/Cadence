from functools import lru_cache
from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    model_config = SettingsConfigDict(
        env_prefix="CADENCE_",
        env_file=".env",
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


@lru_cache
def get_settings() -> Settings:
    return Settings()
