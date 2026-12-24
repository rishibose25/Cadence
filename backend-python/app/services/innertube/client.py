"""Async wrapper over tombulled/innertube (InnerTube Python client).

All calls execute in a worker thread with bounded asyncio timeouts so slow
upstream requests never block the FastAPI event loop. Uses only standard public
unauthenticated InnerTube endpoints (`search`, `browse`, `player`, `next`).
"""

from __future__ import annotations

import asyncio
import importlib.metadata
import logging
import threading
from typing import Any, Protocol

from app.config import Settings
from app.services.innertube.errors import InnerTubeError, InnerTubeErrorCode

logger = logging.getLogger(__name__)


class InnerTubeClientProtocol(Protocol):
    """Minimal protocol implemented by tombulled/innertube adapters and test fakes."""

    @property
    def library_available(self) -> bool: ...

    @property
    def library_version(self) -> str | None: ...

    async def search(self, query: str, params: str | None = None) -> dict[str, Any]: ...

    async def browse(self, browse_id: str, params: str | None = None) -> dict[str, Any]: ...

    async def player(self, video_id: str) -> dict[str, Any]: ...

    async def next(self, video_id: str, playlist_id: str | None = None) -> dict[str, Any]: ...


class InnerTubeClientAdapter:
    """Thread-safe async adapter wrapping tombulled/innertube's InnerTube client."""

    def __init__(self, settings: Settings) -> None:
        self._settings = settings
        self._lock = threading.Lock()
        self._catalog_client: Any = None
        self._player_client: Any = None

    @property
    def library_available(self) -> bool:
        try:
            import innertube  # noqa: F401

            return True
        except Exception:
            return False

    @property
    def library_version(self) -> str | None:
        try:
            return importlib.metadata.version("innertube")
        except Exception:
            try:
                import innertube

                ver = getattr(innertube, "__version__", None)
                return str(ver) if ver else None
            except Exception:
                return None

    def _build_client(self, client_name: str) -> Any:
        try:
            import innertube
        except ImportError as exc:
            raise InnerTubeError(
                code=InnerTubeErrorCode.UNKNOWN,
                http_status=503,
                message="Python package 'innertube' is not installed on the backend.",
                recovery_action="open_backend_update_notice",
                retryable=False,
                is_fallback_eligible=True,
            ) from exc

        version = (self._settings.innertube_client_version or "").strip() or None
        locale = (self._settings.innertube_locale or "en").strip() or "en"
        kwargs: dict[str, Any] = {}
        if version is not None:
            kwargs["client_version"] = version
        try:
            return innertube.InnerTube(client_name, locale=locale, **kwargs)
        except TypeError:
            # Compatibility across older tombulled/innertube signatures
            if version is not None:
                return innertube.InnerTube(client_name, version)
            return innertube.InnerTube(client_name)

    def _get_catalog_client(self) -> Any:
        with self._lock:
            if self._catalog_client is None:
                self._catalog_client = self._build_client(self._settings.innertube_client_name)
            return self._catalog_client

    def _get_player_client(self) -> Any:
        if self._settings.innertube_player_client_name == self._settings.innertube_client_name:
            return self._get_catalog_client()
        with self._lock:
            if self._player_client is None:
                self._player_client = self._build_client(self._settings.innertube_player_client_name)
            return self._player_client

    async def _invoke(self, client_getter: Any, endpoint: str, body: dict[str, Any]) -> dict[str, Any]:
        def _call() -> dict[str, Any]:
            client = client_getter()
            # Power-user raw dispatch works uniformly across tombulled/innertube releases.
            if callable(client):
                result = client(endpoint, body=body)
            else:
                method = getattr(client, endpoint)
                result = method(**body)
            if not isinstance(result, dict):
                raise InnerTubeError(
                    code=InnerTubeErrorCode.UNKNOWN,
                    http_status=502,
                    message=f"InnerTube '{endpoint}' returned an unexpected payload type.",
                    recovery_action="generic_retry",
                    retryable=True,
                    is_fallback_eligible=True,
                )
            return result

        timeout_s = float(self._settings.innertube_timeout_s)
        try:
            return await asyncio.wait_for(asyncio.to_thread(_call), timeout=timeout_s)
        except InnerTubeError:
            raise
        except TimeoutError as exc:
            raise InnerTubeError(
                code=InnerTubeErrorCode.TIMEOUT,
                http_status=504,
                message=f"InnerTube '{endpoint}' request timed out after {timeout_s:.0f}s.",
                recovery_action="retry_later",
                retryable=True,
                is_fallback_eligible=True,
            ) from exc
        except Exception as exc:
            msg = str(exc)
            lowered = msg.lower()
            if "429" in lowered or "too many requests" in lowered or "rate limit" in lowered:
                raise InnerTubeError(
                    code=InnerTubeErrorCode.RATE_LIMITED,
                    http_status=429,
                    message="YouTube rate limited the InnerTube request; retry later.",
                    recovery_action="retry_later",
                    retryable=True,
                    is_fallback_eligible=True,
                ) from exc
            if "timeout" in lowered or "timed out" in lowered:
                raise InnerTubeError(
                    code=InnerTubeErrorCode.TIMEOUT,
                    http_status=504,
                    message="InnerTube upstream connection timed out.",
                    recovery_action="retry_later",
                    retryable=True,
                    is_fallback_eligible=True,
                ) from exc
            logger.warning("InnerTube %s error: %s", endpoint, type(exc).__name__)
            raise InnerTubeError(
                code=InnerTubeErrorCode.NETWORK,
                http_status=502,
                message=f"InnerTube request failed ({type(exc).__name__}).",
                recovery_action="retry_later",
                retryable=True,
                is_fallback_eligible=True,
            ) from exc

    async def search(self, query: str, params: str | None = None) -> dict[str, Any]:
        body: dict[str, Any] = {"query": query}
        if params:
            body["params"] = params
        return await self._invoke(self._get_catalog_client, "search", body)

    async def browse(self, browse_id: str, params: str | None = None) -> dict[str, Any]:
        body: dict[str, Any] = {"browseId": browse_id}
        if params:
            body["params"] = params
        return await self._invoke(self._get_catalog_client, "browse", body)

    async def player(self, video_id: str) -> dict[str, Any]:
        return await self._invoke(self._get_player_client, "player", {"videoId": video_id})

    async def next(self, video_id: str, playlist_id: str | None = None) -> dict[str, Any]:
        body: dict[str, Any] = {"videoId": video_id}
        if playlist_id:
            body["playlistId"] = playlist_id
        return await self._invoke(self._get_catalog_client, "next", body)
