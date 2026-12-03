from contextlib import asynccontextmanager

from fastapi import FastAPI

from app.config import get_settings
from app.db.session import BackendStorage
from app.routers import catalog, health, playback, playlists, podcasts, search, stream, system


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
