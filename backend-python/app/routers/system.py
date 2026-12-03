import hashlib
import json
from datetime import datetime, timezone

from fastapi import APIRouter, Depends
from pydantic import BaseModel

from app.config import Settings, get_settings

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


def build_extractor_descriptor(settings: Settings | None = None) -> ExtractorRuleDescriptor:
    cfg = settings or get_settings()
    allowed_hosts = sorted(cfg.allowed_licensed_hosts())
    payload = {
        "extractor_id": "authorized_provider_policy",
        "bundle_version": 20261201,
        "schema_version": "1.0.0",
        "client_name": "CADENCE_OFFICIAL",
        "client_version": cfg.service_version,
        "audio_itag_preference": [251, 250, 249, 141, 140, 139],
        "signature_param_keys": [],
        "stream_url_hosts": allowed_hosts,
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
    summary="Fetch declarative authorized playback policy and host allowlist",
)
async def get_extractor_rules(
    settings: Settings = Depends(get_settings),
) -> ExtractorRuleDescriptor:
    return build_extractor_descriptor(settings)
