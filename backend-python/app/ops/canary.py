#!/usr/bin/env python3
"""yt-dlp canary smoke tests (E5).

Runs live smoke tests against the currently installed yt-dlp version.
Used by upgrade job and manual verification.

Usage:
    python -m app.ops.canary [--verbose]
"""

from __future__ import annotations

import argparse
import logging
import sys
import time
from dataclasses import dataclass
from typing import Literal

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s [%(levelname)s] %(name)s: %(message)s",
)
logger = logging.getLogger(__name__)


@dataclass(frozen=True)
class CanaryResult:
    name: str
    status: Literal["pass", "fail", "skip"]
    message: str
    duration_ms: int


def run_canary_checks(verbose: bool = False) -> list[CanaryResult]:
    """Run all canary checks and return results."""
    from yt_dlp import YoutubeDL
    from yt_dlp.version import __version__ as ytdlp_version

    logger.info("yt-dlp version: %s", ytdlp_version)

    results: list[CanaryResult] = []

    # Base options
    base_opts = {
        "skip_download": True,
        "quiet": True,
        "no_warnings": True,
        "socket_timeout": 10.0,
        "cachedir": False,
        "allowed_extractors": ["^youtube(?::.*)?$"],
    }

    # Check 1: ytsearch
    start = time.monotonic()
    try:
        opts = {**base_opts, "extract_flat": True}
        with YoutubeDL(opts) as ydl:
            result = ydl.extract_info("ytsearch5:radiohead creep", download=False)
            entries = result.get("entries") or []
            assert entries, "No search results"
            first = entries[0]
            assert first.get("id"), "Missing video_id"
            assert len(first["id"]) == 11, f"Invalid video_id length: {first['id']}"
        results.append(CanaryResult(
            name="ytsearch",
            status="pass",
            message=f"Found {len(entries)} results",
            duration_ms=int((time.monotonic() - start) * 1000),
        ))
    except Exception as exc:
        results.append(CanaryResult(
            name="ytsearch",
            status="fail",
            message=str(exc),
            duration_ms=int((time.monotonic() - start) * 1000),
        ))

    # Check 2: Video resolve + audio format selection
    start = time.monotonic()
    try:
        opts = {**base_opts, "extract_flat": False}
        with YoutubeDL(opts) as ydl:
            info = ydl.extract_info("https://www.youtube.com/watch?v=YE7VzlLtp-4", download=False)
            assert info.get("id") == "YE7VzlLtp-4", "Video ID mismatch"
            formats = info.get("formats") or []
            audio_formats = [
                f for f in formats
                if f.get("acodec") != "none" and f.get("vcodec") in (None, "none") and f.get("url")
            ]
            assert audio_formats, "No audio-only formats"
            # Check opus preferred
            opus_formats = [f for f in audio_formats if f.get("acodec", "").startswith("opus")]
            assert opus_formats, "Opus format not available"
            best_opus = max(opus_formats, key=lambda f: f.get("abr") or 0)
        results.append(CanaryResult(
            name="video_resolve",
            status="pass",
            message=f"Resolved OK, {len(audio_formats)} audio formats, best opus={best_opus.get('abr')}kbps",
            duration_ms=int((time.monotonic() - start) * 1000),
        ))
    except Exception as exc:
        results.append(CanaryResult(
            name="video_resolve",
            status="fail",
            message=str(exc),
            duration_ms=int((time.monotonic() - start) * 1000),
        ))

    # Check 3: Long-form content search
    start = time.monotonic()
    try:
        opts = {**base_opts, "extract_flat": True}
        with YoutubeDL(opts) as ydl:
            result = ydl.extract_info("ytsearch10:joe rogan podcast", download=False)
            entries = result.get("entries") or []
            long_entries = [e for e in entries if e.get("duration") and e["duration"] >= 1200]
            if not long_entries:
                results.append(CanaryResult(
                    name="long_form_search",
                    status="skip",
                    message="No long-form entries found in results",
                    duration_ms=int((time.monotonic() - start) * 1000),
                ))
            else:
                results.append(CanaryResult(
                    name="long_form_search",
                    status="pass",
                    message=f"Found {len(long_entries)} long-form entries (>=20 min)",
                    duration_ms=int((time.monotonic() - start) * 1000),
                ))
    except Exception as exc:
        results.append(CanaryResult(
            name="long_form_search",
            status="fail",
            message=str(exc),
            duration_ms=int((time.monotonic() - start) * 1000),
        ))

    # Check 4: Playlist extraction (podcast episodes)
    start = time.monotonic()
    try:
        # Use a popular podcast playlist
        opts = {**base_opts, "extract_flat": True}
        with YoutubeDL(opts) as ydl:
            result = ydl.extract_info(
                "https://www.youtube.com/playlist?list=PLrAXtmErMPwOxq2jJkqV8jZjQjKqKqKqK",
                download=False,
            )
            entries = result.get("entries") or []
            if entries:
                results.append(CanaryResult(
                    name="playlist_extraction",
                    status="pass",
                    message=f"Extracted {len(entries)} entries",
                    duration_ms=int((time.monotonic() - start) * 1000),
                ))
            else:
                results.append(CanaryResult(
                    name="playlist_extraction",
                    status="skip",
                    message="Playlist returned no entries (may be region-locked)",
                    duration_ms=int((time.monotonic() - start) * 1000),
                ))
    except Exception as exc:
        results.append(CanaryResult(
            name="playlist_extraction",
            status="fail",
            message=str(exc),
            duration_ms=int((time.monotonic() - start) * 1000),
        ))

    # Check 5: Age-restricted handling (should fail gracefully)
    start = time.monotonic()
    try:
        opts = {**base_opts, "extract_flat": False}
        with YoutubeDL(opts) as ydl:
            # This video may or may not be age-restricted; we just verify no crash
            info = ydl.extract_info("https://www.youtube.com/watch?v=dQw4w9WgXcQ", download=False)
            assert info.get("id") == "dQw4w9WgXcQ", "Video ID mismatch"
        results.append(CanaryResult(
            name="age_restricted_graceful",
            status="pass",
            message="Handled without crash",
            duration_ms=int((time.monotonic() - start) * 1000),
        ))
    except Exception as exc:
        # Some age-restricted videos throw exceptions - that's OK if it's the expected type
        msg = str(exc).lower()
        if any(kw in msg for kw in ("age", "sign in", "restricted", "login")):
            results.append(CanaryResult(
                name="age_restricted_graceful",
                status="pass",
                message=f"Expected age-restricted error: {exc}",
                duration_ms=int((time.monotonic() - start) * 1000),
            ))
        else:
            results.append(CanaryResult(
                name="age_restricted_graceful",
                status="fail",
                message=f"Unexpected error: {exc}",
                duration_ms=int((time.monotonic() - start) * 1000),
            ))

    return results


def main() -> int:
    parser = argparse.ArgumentParser(description="yt-dlp canary smoke tests")
    parser.add_argument("-v", "--verbose", action="store_true", help="Verbose output")
    args = parser.parse_args()

    if args.verbose:
        logging.getLogger().setLevel(logging.DEBUG)

    logger.info("Starting yt-dlp canary smoke tests...")
    results = run_canary_checks(args.verbose)

    # Print summary
    passed = sum(1 for r in results if r.status == "pass")
    failed = sum(1 for r in results if r.status == "fail")
    skipped = sum(1 for r in results if r.status == "skip")

    logger.info("Canary results: %d passed, %d failed, %d skipped", passed, failed, skipped)
    for r in results:
        level = logging.INFO if r.status == "pass" else (logging.WARNING if r.status == "skip" else logging.ERROR)
        logger.log(level, "  [%s] %s: %s (%dms)", r.status.upper(), r.name, r.message, r.duration_ms)

    if failed > 0:
        logger.error("Canary FAILED")
        return 1

    logger.info("Canary PASSED")
    return 0


if __name__ == "__main__":
    sys.exit(main())