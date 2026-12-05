from contextlib import asynccontextmanager
import logging

from fastapi import FastAPI

from app.config import get_settings
from app.db.session import BackendStorage
from app.routers import catalog, health, playback, playlists, podcasts, search, stream, system
from app.services.url_security import redact_sensitive_text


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
    app.state.storage = storage
    try:
        yield
    finally:
        await storage.close()


def create_app() -> FastAPI:
    _install_log_redaction()
    settings = get_settings()
    app = FastAPI(
        title="Cadence Catalog API",
        version=settings.service_version,
        description="Unified audio-only music catalog API, MusicFilter policy owner, and authorized playback resolver.",
        lifespan=lifespan,
    )
    app.include_router(health.router)
    app.include_router(search.router)
    app.include_router(catalog.router)
    app.include_router(playlists.router)
    app.include_router(podcasts.router)
    app.include_router(playback.router)
    app.include_router(stream.router)
    app.include_router(system.router)

    # Versioned v1 aliases
    app.include_router(catalog.router, prefix="/v1")
    app.include_router(playback.router, prefix="/v1")
    return app


app = create_app()
