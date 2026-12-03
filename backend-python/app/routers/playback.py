from fastapi import APIRouter, Depends, Header

from app.dependencies import get_playback_pipeline
from app.schemas.track import (
    PlaybackRefreshRequest,
    PlaybackResolution,
    PlaybackResolutionRequest,
)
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


@router.post(
    "/refresh",
    response_model=PlaybackResolution,
    summary="Refresh an expiring authorized audio playback descriptor through documented provider refresh flow",
)
async def refresh_playback(
    request: PlaybackRefreshRequest,
    authorization: str | None = Header(default=None),
    pipeline: PlaybackResolutionPipeline = Depends(get_playback_pipeline),
) -> PlaybackResolution:
    auth_context = ProviderAuthContext.from_authorization_header(authorization)
    resolve_req = PlaybackResolutionRequest(
        source=request.source,
        source_id=request.source_id,
        track_id=request.track_id,
        quality=request.quality,
        request_id=request.request_id,
        refresh=True,
        accept_codecs=request.accept_codecs,
        allow_transcode=request.allow_transcode,
        preferred_codec=request.preferred_codec,
    )
    return await pipeline.resolve(resolve_req, auth_context=auth_context)
