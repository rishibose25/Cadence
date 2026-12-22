"""Synchronous YoutubeDL wrapper with sandboxed options (E2).

Runs in a worker process (ProcessPoolExecutor). All yt-dlp calls are blocking.
Returns plain dicts via `ydl.sanitize_info()` so only JSON-serializable data
crosses the process boundary.
"""

from __future__ import annotations

from dataclasses import dataclass
import logging
import os
import tempfile
from typing import Any

from yt_dlp import YoutubeDL

from app.config import Settings
from app.services.ytdlp.errors import YtdlpWorkerError, map_ytdlp_exception
from app.services.ytdlp.validation import ValidatedResolveParams, ValidatedSearchQuery

logger = logging.getLogger(__name__)


@dataclass(frozen=True)
class YtdlpOptions:
    """Sandboxed YoutubeDL options (design §3)."""

    skip_download: bool = True
    quiet: bool = True
    no_warnings: bool = True
    allowed_extractors: list[str] | None = None
    extract_flat: bool | str = True  # True for search/episodes, False for resolve
    socket_timeout: float = 10.0
    postprocessors: list[dict] | None = None
    progress_hooks: list = None
    postprocessor_hooks: list = None
    cachedir: bool | str = False
    writedescription: bool = False
    writeinfojson: bool = False
    writethumbnail: bool = False
    writesubtitles: bool = False
    writeautomaticsub: bool = False
    getcomments: bool = False
    cookiefile: str | None = None
    js_runtimes: dict[str, dict] | None = None
    extractor_args: dict[str, dict] | None = None
    logger: Any = None  # RedactingLogger instance
    # Defense-in-depth: ensure no disk writes
    noplaylist: bool = False  # handled by URL choice
    ignoreerrors: bool = False  # must surface errors
    simulate: bool | None = None  # effect on formats[] UNVERIFIED (U5)

    def to_dict(self) -> dict[str, Any]:
        d = {
            "skip_download": self.skip_download,
            "quiet": self.quiet,
            "no_warnings": self.no_warnings,
            "extract_flat": self.extract_flat,
            "socket_timeout": self.socket_timeout,
            "postprocessors": self.postprocessors or [],
            "progress_hooks": self.progress_hooks or [],
            "postprocessor_hooks": self.postprocessor_hooks or [],
            "cachedir": self.cachedir,
            "writedescription": self.writedescription,
            "writeinfojson": self.writeinfojson,
            "writethumbnail": self.writethumbnail,
            "writesubtitles": self.writesubtitles,
            "writeautomaticsub": self.writeautomaticsub,
            "getcomments": self.getcomments,
            "ignoreerrors": self.ignoreerrors,
        }
        if self.allowed_extractors is not None:
            d["allowed_extractors"] = self.allowed_extractors
        if self.cookiefile:
            d["cookiefile"] = self.cookiefile
        if self.js_runtimes:
            d["js_runtimes"] = self.js_runtimes
        if self.extractor_args:
            d["extractor_args"] = self.extractor_args
        if self.logger:
            d["logger"] = self.logger
        if self.simulate is not None:
            d["simulate"] = self.simulate
        if self.noplaylist:
            d["noplaylist"] = True
        return d


class _RedactingLogger:
    """Logger that strips URLs, tokens, cookies from yt-dlp debug output."""

    def __init__(self, base_logger: logging.Logger | None = None):
        self._logger = base_logger or logger
        # Patterns to redact
        import re
        self._url_re = re.compile(r"https?://\S+")
        self._token_re = re.compile(r"(?i)(token|cookie|auth|signature|sig|key|secret|password)=([^&\s]+)")
        self._ip_re = re.compile(r"\b\d{1,3}(?:\.\d{1,3}){3}\b")

    def _redact(self, msg: str) -> str:
        if not isinstance(msg, str):
            msg = str(msg)
        msg = self._url_re.sub("[URL]", msg)
        msg = self._token_re.sub(r"\1=[REDACTED]", msg)
        msg = self._ip_re.sub("[IP]", msg)
        return msg

    def debug(self, msg: str) -> None:
        self._logger.debug(self._redact(msg))

    def info(self, msg: str) -> None:
        self._logger.info(self._redact(msg))

    def warning(self, msg: str) -> None:
        self._logger.warning(self._redact(msg))

    def error(self, msg: str) -> None:
        self._logger.error(self._redact(msg))


def build_ytdlp_options(settings: Settings, *, for_search: bool = False) -> YtdlpOptions:
    """Builds sandboxed options per Settings (design §3)."""
    # JS runtime config (V7)
    js_runtimes: dict[str, dict] | None = None
    if settings.ytdlp_js_runtime and settings.ytdlp_js_runtime.lower() != "none":
        js_runtimes = {settings.ytdlp_js_runtime.lower(): {"path": None}}

    # Extractor args (V6/V11) — U4: exact values UNVERIFIED
    extractor_args: dict[str, dict] | None = None
    if settings.ytdlp_player_clients:
        clients = settings.ytdlp_player_client_list()
        if clients:
            extractor_args = {"youtube": {"player_client": clients}}
    if settings.ytdlp_po_token:
        if extractor_args is None:
            extractor_args = {"youtube": {}}
        extractor_args["youtube"]["po_token"] = [settings.ytdlp_po_token]

    # Allowed extractors regex (design; U3 semantics UNVERIFIED)
    allowed_extractors = ["^youtube(?::.*)?$"]

    return YtdlpOptions(
        socket_timeout=settings.ytdlp_socket_timeout_s,
        cookiefile=settings.ytdlp_cookie_file,
        js_runtimes=js_runtimes,
        extractor_args=extractor_args,
        allowed_extractors=allowed_extractors,
        extract_flat=True if for_search else False,
        logger=_RedactingLogger(),
    )


def extract_info(
    url: str,
    options: YtdlpOptions,
    *,
    download: bool = False,
) -> dict[str, Any]:
    """Runs yt-dlp extraction in worker process. Returns sanitized dict."""
    # Run with a clean, isolated temp dir as cwd to avoid any config reads
    # (U7: library-mode config reads UNVERIFIED — defense in depth)
    with tempfile.TemporaryDirectory() as tmpdir:
        old_cwd = os.getcwd()
        old_home = os.environ.get("HOME")
        try:
            os.chdir(tmpdir)
            # Minimal HOME to discourage config discovery
            os.environ["HOME"] = tmpdir

            opts_dict = options.to_dict()
            with YoutubeDL(opts_dict) as ydl:
                info = ydl.extract_info(url, download=download)
                if info is None:
                    raise ValueError("yt-dlp returned None (no info extracted)")
                return ydl.sanitize_info(info)
        finally:
            os.chdir(old_cwd)
            if old_home is not None:
                os.environ["HOME"] = old_home
            else:
                os.environ.pop("HOME", None)


def _guarded_extract(operation: str, video_id: str | None, fn) -> dict[str, Any]:
    """Runs a worker entry point, mapping any failure to a picklable YtdlpWorkerError.

    Raw yt-dlp exceptions cannot pickle across the ProcessPoolExecutor boundary
    (unpicklable context refs -> PicklingError in the parent; found in E9 E2E).
    Mapping here (in the child) and raising `from None` keeps only plain scalars
    in the exception that crosses back to the parent.
    """
    try:
        return fn()
    except YtdlpWorkerError:
        raise
    except Exception as exc:
        typed = map_ytdlp_exception(exc, video_id=video_id, operation=operation)
        raise YtdlpWorkerError.from_typed(typed) from None


def resolve_video(
    params: ValidatedResolveParams,
    settings: Settings,
) -> dict[str, Any]:
    """Resolves a single video (extract_flat=False)."""
    def _run() -> dict[str, Any]:
        opts = build_ytdlp_options(settings, for_search=False)
        url = params.canonical_url()
        return extract_info(url, opts, download=False)
    return _guarded_extract("resolve", params.video_id, _run)


def search_ytsearch(
    query: ValidatedSearchQuery,
    settings: Settings,
) -> dict[str, Any]:
    """Performs search via ytsearch prefix (V8)."""
    def _run() -> dict[str, Any]:
        opts = build_ytdlp_options(settings, for_search=True)
        search_url = query.ytsearch_prefix()
        return extract_info(search_url, opts, download=False)
    return _guarded_extract("search", None, _run)


def search_music_url(
    query: ValidatedSearchQuery,
    settings: Settings,
) -> dict[str, Any]:
    """Performs search via music.youtube.com URL (V9)."""
    def _run() -> dict[str, Any]:
        opts = build_ytdlp_options(settings, for_search=True)
        search_url = build_music_search_url(query.query)
        return extract_info(search_url, opts, download=False)
    return _guarded_extract("search", None, _run)


def list_playlist_episodes(
    playlist: ValidatedPlaylistId,
    settings: Settings,
) -> dict[str, Any]:
    """Extracts flat playlist entries for podcast episodes (E4)."""
    def _run() -> dict[str, Any]:
        opts = build_ytdlp_options(settings, for_search=True)
        url = playlist.canonical_url()
        return extract_info(url, opts, download=False)
    return _guarded_extract("episodes", None, _run)


def build_music_search_url(query: str) -> str:
    """Builds music.youtube.com search URL (V9)."""
    from urllib.parse import quote_plus
    return f"https://music.youtube.com/search?q={quote_plus(query)}"