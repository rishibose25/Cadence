from fastapi import APIRouter, Depends, HTTPException, status

from app.dependencies import get_catalog_source
from app.schemas.track import PlaylistSummary
from app.services.catalog_source import CatalogError, CatalogSource

router = APIRouter(prefix="/playlists", tags=["playlists"])


@router.get(
    "/{playlist_id}",
    response_model=PlaylistSummary,
    summary="Get filtered playlist metadata",
)
async def get_playlist(
    playlist_id: str,
    source: CatalogSource = Depends(get_catalog_source),
) -> PlaylistSummary:
    try:
        playlist = await source.get_playlist(playlist_id)
    except CatalogError as exc:
        raise HTTPException(
            status_code=exc.status_code,
            detail={"code": exc.code, "message": exc.message},
        ) from exc
    if playlist is None:
        raise HTTPException(
            status_code=status.HTTP_404_NOT_FOUND,
            detail={"code": "not_found", "message": f"Playlist '{playlist_id}' not found."},
        )
    return playlist
