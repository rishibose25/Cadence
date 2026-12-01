import hashlib
import json
from datetime import datetime, timezone

from fastapi import APIRouter
from pydantic import BaseModel

router = APIRouter(prefix="/system", tags=["system"])


class ExtractorRuleDescriptor(BaseModel):
    extractor_id: str
    bundle_version: int
    schema_version: str
    updated_at_iso: str
    client_name: str
    client_version: str
    audio_itag_preference: list[int]
    signature_param_keys: list[str]
    stream_url_hosts: list[str]
    sha256: str


def build_extractor_descriptor() -> ExtractorRuleDescriptor:
    payload = {
        "extractor_id": "ytmusic_audio_rules",
        "bundle_version": 20261201,
        "schema_version": "1.0.0",
        "client_name": "ANDROID_MUSIC",
        "client_version": "7.29.52",
        "audio_itag_preference": [251, 250, 249, 141, 140, 139],
        "signature_param_keys": ["sig", "s", "n"],
        "stream_url_hosts": ["googlevideo.com", "youtube.com", "music.youtube.com"],
    }
    canonical = json.dumps(payload, sort_keys=True, separators=(",", ":")).encode("utf-8")
    digest = hashlib.sha256(canonical).hexdigest()
    return ExtractorRuleDescriptor(
        **payload,
        updated_at_iso=datetime.now(timezone.utc).isoformat(),
        sha256=digest,
    )


@router.get(
    "/extractor-rules",
    response_model=ExtractorRuleDescriptor,
    summary="Fetch declarative hot-updatable audio extractor configuration",
)
async def get_extractor_rules() -> ExtractorRuleDescriptor:
    return build_extractor_descriptor()
