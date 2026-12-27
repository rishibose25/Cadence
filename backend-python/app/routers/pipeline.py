"""Typed fallback reporting and ephemeral stream contract models (Stage 3)."""

from __future__ import annotations

from collections import deque
from enum import Enum
from typing import Literal

from fastapi import APIRouter
from pydantic import BaseModel, ConfigDict, Field


class PipelineAudioCodec(str, Enum):
    OPUS = "OPUS"
    AAC = "AAC"
    FLAC = "FLAC"
    PCM = "PCM"
    OTHER = "OTHER"


class PipelineResolverKind(str, Enum):
    NATIVE_INNERTUBE = "NATIVE_INNERTUBE"
    YT_DLP_SIDECAR = "YT_DLP_SIDECAR"
    LOCAL_FILE = "LOCAL_FILE"
    OFFLINE_DOWNLOAD = "OFFLINE_DOWNLOAD"


class PipelineFallbackReason(str, Enum):
    SIGNATURE_CIPHER = "SIGNATURE_CIPHER"
    PO_TOKEN_REQUIRED = "PO_TOKEN_REQUIRED"
    AGE_RESTRICTED = "AGE_RESTRICTED"
    HTTP_403_EXPIRED = "HTTP_403_EXPIRED"
    HTTP_403_FORBIDDEN = "HTTP_403_FORBIDDEN"
    TIMEOUT = "TIMEOUT"
    EXTRACTOR_RUNTIME_MISSING = "EXTRACTOR_RUNTIME_MISSING"
    NO_MATCHING_AUDIO_FORMAT = "NO_MATCHING_AUDIO_FORMAT"
    NETWORK_UNAVAILABLE = "NETWORK_UNAVAILABLE"
    UNKNOWN_UPSTREAM_ERROR = "UNKNOWN_UPSTREAM_ERROR"


class PipelineFallbackEvent(BaseModel):
    model_config = ConfigDict(extra="forbid")

    video_id: str = Field(min_length=4, max_length=64)
    from_resolver: PipelineResolverKind
    to_resolver: PipelineResolverKind | None = None
    reason: PipelineFallbackReason
    http_status: int | None = Field(default=None, ge=100, le=599)
    latency_ms: int = Field(ge=0)
    extractor_version: str | None = None
    js_runtime_used: str | None = None
    occurred_at_epoch_ms: int = Field(gt=0)


class FallbackReportAck(BaseModel):
    model_config = ConfigDict(extra="forbid")

    accepted: Literal[1] = 1
    buffered_events: int = Field(ge=0)


router = APIRouter(prefix="/v1/streams", tags=["playback pipeline"])
_fallback_events: deque[PipelineFallbackEvent] = deque(maxlen=1000)


@router.post(
    "/fallback-report",
    response_model=FallbackReportAck,
    status_code=202,
    summary="Record a resolver fallback transition without storing stream URLs",
)
async def record_fallback_report(event: PipelineFallbackEvent) -> FallbackReportAck:
    _fallback_events.append(event)
    return FallbackReportAck(accepted=1, buffered_events=len(_fallback_events))


@router.get(
    "/fallback-report",
    response_model=list[PipelineFallbackEvent],
    summary="Inspect recent buffered fallback transitions",
)
async def list_fallback_reports(limit: int = 50) -> list[PipelineFallbackEvent]:
    bounded = max(1, min(limit, 500))
    return list(_fallback_events)[-bounded:]
