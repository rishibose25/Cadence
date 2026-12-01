from fastapi import APIRouter, Depends

from app.config import Settings, get_settings
from app.schemas.track import HealthResponse

router = APIRouter(tags=["health"])


@router.get("/health", response_model=HealthResponse, summary="Backend health check")
async def health_check(settings: Settings = Depends(get_settings)) -> HealthResponse:
    return HealthResponse(
        status="ok",
        service=settings.service_name,
        version=settings.service_version,
        contract_version=settings.contract_version,
        music_filter_active=True,
        database_configured=bool(settings.database_url),
        redis_configured=bool(settings.redis_url),
    )
