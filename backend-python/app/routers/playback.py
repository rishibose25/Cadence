from fastapi import APIRouter, Depends, Header

from app.dependencies import get_playback_pipeline
from app.schemas.track import PlaybackResolution, PlaybackResolutionRequest
from app.services.playback_resolver import (
    PlaybackResolutionPipeline,
    ProviderAuthContext,
)

router = APIRouter(prefix="/playback", tags=["playback"])


@router.post(
    "/resolve",
    response_model=PlaybackResolution,
    summary="Resolve authorized audio playback descriptor through documented provider adapters",
)
async def resolve_playback(
    request: PlaybackResolutionRequest,
    authorization: str | None = Header(default=None),
    pipeline: PlaybackResolutionPipeline = Depends(get_playback_pipeline),
) -> PlaybackResolution:
    auth_context = ProviderAuthContext.from_authorization_header(authorization)
    return await pipeline.resolve(request, auth_context=auth_context)
