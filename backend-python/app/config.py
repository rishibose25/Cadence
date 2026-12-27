from functools import lru_cache
from pydantic import Field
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
    cors_allowed_origins: str = ""
    max_music_duration_seconds: int = 720

    # Authorized remote playback provider configuration (set via environment / Secrets store)
    licensed_api_base_url: str | None = None
    licensed_api_token: str | None = None
    licensed_allowed_hosts: str = "audio.licensed-catalog.example,cdn.licensed-catalog.example"
    youtube_api_key: str | None = None
    youtube_api_base_url: str = "https://www.googleapis.com/youtube/v3"
    allow_verified_rss_enclosure_hosts: bool = True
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

    # yt-dlp backend settings (E2)
    ytdlp_enabled: bool = True
    ytdlp_version_expected: str = "2026.12.6"
    ytdlp_workers: int = Field(default=2, ge=1, le=8)
    ytdlp_request_timeout_s: float = Field(default=15.0, ge=5.0, le=60.0)
    ytdlp_socket_timeout_s: float = Field(default=10.0, ge=5.0, le=30.0)
    ytdlp_cookie_file: str | None = Field(default=None, repr=False)
    ytdlp_js_runtime: str = "deno"  # deno | node | bun | quickjs | none
    ytdlp_player_clients: str = "tv_samsung,visionos"  # comma-separated; see extractor_args
    ytdlp_po_token: str | None = Field(default=None, repr=False)
    ytdlp_resolved_ttl_s: int = Field(default=18000, ge=60, le=86400)
    ytdlp_cache_margin_s: int = Field(default=300, ge=60, le=3600)
    ytdlp_search_ttl_s: int = Field(default=180, ge=30, le=3600)
    ytdlp_audio_cache_dir: str | None = None
    ytdlp_audio_cache_max_bytes: int = Field(default=0, ge=0)
    ytdlp_api_token: str | None = Field(default=None, repr=False)
    # E11 hardening: per-client rate limit for /v1 yt-dlp routes (search/resolve/
    # stream/episodes). 0 disables. Default generous for single-user self-hosting
    # (Media3 Range streaming bursts); protects worker pool from runaway clients.
    ytdlp_rate_limit_per_minute: int = Field(default=120, ge=0, le=100000)

    # InnerTube backend settings (tombulled/innertube)
    innertube_enabled: bool = True
    innertube_client_name: str = "WEB_REMIX"
    innertube_player_client_name: str = "WEB_REMIX"
    innertube_client_version: str | None = None
    innertube_locale: str = "en"
    innertube_search_ttl_s: int = Field(default=180, ge=30, le=3600)
    innertube_resolved_ttl_s: int = Field(default=18000, ge=60, le=86400)
    innertube_cache_margin_s: int = Field(default=300, ge=60, le=3600)
    innertube_timeout_s: float = Field(default=12.0, ge=3.0, le=60.0)
    innertube_fallback_to_ytdlp: bool = True

    def allowed_licensed_hosts(self) -> frozenset[str]:
        return frozenset(
            host.strip().lower()
            for host in self.licensed_allowed_hosts.split(",")
            if host.strip()
        )

    def normalized_search_primary(self) -> str:
        val = (self.search_primary or "innertube").strip().lower()
        return val if val in {"innertube", "data_api"} else "innertube"

    def ytdlp_player_client_list(self) -> list[str]:
        return [c.strip() for c in (self.ytdlp_player_clients or "").split(",") if c.strip()]


@lru_cache
def get_settings() -> Settings:
    return Settings()