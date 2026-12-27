from contextlib import asynccontextmanager
import logging

from fastapi import FastAPI, Request
from fastapi.middleware.cors import CORSMiddleware

from app.config import get_settings
from app.db.session import BackendStorage
from app.routers import catalog, health, playback, playlists, podcasts, search, stream, system
from app.routers import yt_search, yt_stream, yt_podcasts, innertube, pipeline, listen_together, auth_relay
from app.services.innertube import InnerTubeCache, InnerTubeService
from app.services.url_security import redact_sensitive_text
from app.services.youtube_data_api_client import YouTubeDataApiClient
from app.services.ytdlp import YtdlpWorkerPool


class _SensitiveLogRedactionFilter(logging.Filter):
    """Redacts API keys, Bearer tokens, and auth headers from backend request logs."""

    def filter(self, record: logging.LogRecord) -> bool:
        try:
            rendered = record.getMessage()
            sanitized = redact_sensitive_text(rendered)
            if sanitized != rendered:
                record.msg = sanitized
                record.args = ()
        except Exception:
            pass
        return True


def _install_log_redaction() -> None:
    redaction_filter = _SensitiveLogRedactionFilter()
    for logger_name in ("", "uvicorn", "uvicorn.access", "uvicorn.error", "httpx", "httpcore"):
        logger = logging.getLogger(logger_name)
        if not any(isinstance(f, _SensitiveLogRedactionFilter) for f in logger.filters):
            logger.addFilter(redaction_filter)


@asynccontextmanager
async def lifespan(app: FastAPI):
    settings = get_settings()
    storage = BackendStorage(settings)
    data_api_client = YouTubeDataApiClient(
        settings=settings,
        redis_client=storage.redis,
    )

    # Initialize yt-dlp worker pool if enabled
    ytdlp_pool: YtdlpWorkerPool | None = None
    if settings.ytdlp_enabled:
        ytdlp_pool = YtdlpWorkerPool(settings)
        await ytdlp_pool.start()
        app.state.ytdlp_worker_pool = ytdlp_pool

    if settings.innertube_enabled:
        innertube_cache = InnerTubeCache(settings=settings, storage=storage)
        app.state.innertube_service = InnerTubeService(settings=settings, cache=innertube_cache)

    app.state.storage = storage
    app.state.data_api_client = data_api_client
    try:
        yield
    finally:
        if ytdlp_pool is not None:
            await ytdlp_pool.stop()
        await data_api_client.close()
        await storage.close()


def create_app() -> FastAPI:
    _install_log_redaction()
    settings = get_settings()
    app = FastAPI(
        title="Cadence Catalog API",
        version=settings.service_version,
        description=(
            "Provider-based audio-only catalog coordination API, official YouTube Data API v3 "
            "metadata backbone, publisher podcast RSS/Atom feed loader, MusicFilter policy owner, "
            "and yt-dlp search/resolve/stream backend."
        ),
        lifespan=lifespan,
    )

    cors_origins = [
        origin.strip()
        for origin in settings.cors_allowed_origins.split(",")
        if origin.strip()
    ]
    if cors_origins:
        app.add_middleware(
            CORSMiddleware,
            allow_origins=cors_origins,
            allow_methods=["GET", "POST", "OPTIONS"],
            allow_headers=["Authorization", "Content-Type", "X-Request-Id"],
        )

    @app.middleware("http")
    async def add_security_headers(request: Request, call_next):
        response = await call_next(request)
        response.headers.setdefault("X-Content-Type-Options", "nosniff")
        response.headers.setdefault("Referrer-Policy", "no-referrer")
        response.headers.setdefault("X-Frame-Options", "DENY")
        return response

    # Existing routers
    app.include_router(health.router)
    app.include_router(search.router)
    app.include_router(catalog.router)
    app.include_router(playlists.router)
    app.include_router(podcasts.router)
    app.include_router(playback.router)
    app.include_router(stream.router)
    app.include_router(system.router)

    # New yt-dlp routers (E2/E4)
    app.include_router(yt_search.router)
    app.include_router(yt_stream.router)
    app.include_router(yt_podcasts.router)

    # InnerTube (tombulled/innertube) router
    app.include_router(innertube.router)

    # Playback pipeline fallback reporting, metadata-only sync relay & browser auth relay
    app.include_router(pipeline.router)
    app.include_router(listen_together.router)
    app.include_router(auth_relay.router)

    # Versioned v1 aliases
    app.include_router(health.router, prefix="/v1")
    app.include_router(catalog.router, prefix="/v1")
    app.include_router(playback.router, prefix="/v1")

    return app


app = create_app()