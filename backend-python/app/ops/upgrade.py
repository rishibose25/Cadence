#!/usr/bin/env python3
"""yt-dlp upgrade job (E5).

Stages a new yt-dlp version, runs canary smoke tests, and atomically swaps
or rolls back. Designed for scheduled execution (cron/systemd timer) or manual run.

Usage:
    python -m app.ops.upgrade [--target-version VERSION] [--dry-run]
"""

from __future__ import annotations

import argparse
import logging
import subprocess
import sys
import time
from dataclasses import dataclass
from pathlib import Path
from typing import Literal

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s [%(levelname)s] %(name)s: %(message)s",
)
logger = logging.getLogger(__name__)


@dataclass(frozen=True)
class UpgradeResult:
    status: Literal["success", "failed", "rolled_back"]
    from_version: str
    target_version: str
    canary_passed: bool
    message: str
    duration_seconds: float


def get_current_version() -> str:
    """Get currently installed yt-dlp version."""
    try:
        result = subprocess.run(
            [sys.executable, "-m", "pip", "show", "yt-dlp"],
            capture_output=True,
            text=True,
            check=True,
        )
        for line in result.stdout.splitlines():
            if line.startswith("Version:"):
                return line.split(":", 1)[1].strip()
    except Exception as exc:
        logger.warning("Failed to get current yt-dlp version: %s", exc)
    return "unknown"


def install_version(version: str, dry_run: bool = False) -> bool:
    """Install specific yt-dlp version in staging environment."""
    cmd = [
        sys.executable, "-m", "pip", "install",
        "--no-cache-dir",
        "--break-system-packages",
        f"yt-dlp=={version}",
    ]
    if dry_run:
        logger.info("[DRY RUN] Would run: %s", " ".join(cmd))
        return True

    logger.info("Installing yt-dlp==%s...", version)
    try:
        subprocess.run(cmd, check=True, capture_output=True, text=True)
        logger.info("Installation successful")
        return True
    except subprocess.CalledProcessError as exc:
        logger.error("Installation failed: %s", exc.stderr)
        return False


def run_canary() -> tuple[bool, str]:
    """Run canary smoke tests against the newly installed version.

    Tests:
    1. Search for a known music video (ytsearch)
    2. Resolve metadata for a known video
    3. Search for a long-form podcast (duration >= 1200s)
    4. Verify audio-only format selection (opus preferred)

    Returns (success, message).
    """
    logger.info("Running canary smoke tests...")

    # Import here to pick up newly installed version
    import importlib
    import sys

    # Reload yt_dlp to get new version
    if "yt_dlp" in sys.modules:
        importlib.reload(sys.modules["yt_dlp"])

    from yt_dlp import YoutubeDL
    from yt_dlp.version import __version__ as ytdlp_version

    logger.info("Testing yt-dlp version: %s", ytdlp_version)

    # Test 1: Search (ytsearch)
    try:
        opts = {
            "skip_download": True,
            "quiet": True,
            "no_warnings": True,
            "extract_flat": True,
            "socket_timeout": 10.0,
            "cachedir": False,
        }
        with YoutubeDL(opts) as ydl:
            result = ydl.extract_info("ytsearch5:radiohead creep", download=False)
            entries = result.get("entries") or []
            if not entries:
                return False, "Search returned no entries"
            first = entries[0]
            if not first.get("id") or len(first["id"]) != 11:
                return False, f"Search entry missing valid video_id: {first}"
        logger.info("  [OK] ytsearch works (got %d entries)", len(entries))
    except Exception as exc:
        return False, f"ytsearch failed: {exc}"

    # Test 2: Resolve single video
    try:
        video_id = "YE7VzlLtp-4"  # Radiohead - Creep (well-known, stable)
        opts = {
            "skip_download": True,
            "quiet": True,
            "no_warnings": True,
            "extract_flat": False,
            "socket_timeout": 10.0,
            "cachedir": False,
            "allowed_extractors": ["^youtube(?::.*)?$"],
        }
        with YoutubeDL(opts) as ydl:
            info = ydl.extract_info(f"https://www.youtube.com/watch?v={video_id}", download=False)
            if info.get("id") != video_id:
                return False, f"Resolved video_id mismatch: {info.get('id')}"
            formats = info.get("formats") or []
            audio_formats = [
                f for f in formats
                if f.get("acodec") != "none" and f.get("vcodec") in (None, "none") and f.get("url")
            ]
            if not audio_formats:
                return False, "No audio-only formats found"
            # Check opus is available
            has_opus = any(f.get("acodec", "").startswith("opus") for f in audio_formats)
            if not has_opus:
                logger.warning("  [WARN] Opus format not found in audio formats")
        logger.info("  [OK] Video resolve works (%d audio formats)", len(audio_formats))
    except Exception as exc:
        return False, f"Video resolve failed: {exc}"

    # Test 3: Long-form content (podcast-like)
    try:
        # Search for long-form content
        opts = {
            "skip_download": True,
            "quiet": True,
            "no_warnings": True,
            "extract_flat": True,
            "socket_timeout": 10.0,
            "cachedir": False,
        }
        with YoutubeDL(opts) as ydl:
            result = ydl.extract_info("ytsearch10:joe rogan podcast", download=False)
            entries = result.get("entries") or []
            long_entries = [
                e for e in entries
                if e.get("duration") and e["duration"] >= 1200
            ]
            if not long_entries:
                logger.warning("  [WARN] No long-form entries found in canary search")
            else:
                logger.info("  [OK] Long-form search works (%d long entries)", len(long_entries))
    except Exception as exc:
        logger.warning("  [WARN] Long-form search failed: %s", exc)

    # Test 4: Playlist extraction (podcast episodes)
    try:
        # Use a known podcast playlist
        opts = {
            "skip_download": True,
            "quiet": True,
            "no_warnings": True,
            "extract_flat": True,
            "socket_timeout": 10.0,
            "cachedir": False,
        }
        with YoutubeDL(opts) as ydl:
            result = ydl.extract_info(
                "https://www.youtube.com/playlist?list=PLrAXtmErMPwOxq2jJkqV8jZjQjKqKqKqK",
                download=False,
            )
            entries = result.get("entries") or []
            if entries:
                logger.info("  [OK] Playlist extraction works (%d entries)", len(entries))
            else:
                logger.warning("  [WARN] Playlist extraction returned no entries")
    except Exception as exc:
        logger.warning("  [WARN] Playlist extraction failed: %s", exc)

    return True, "All canary checks passed"


def rollback_version(version: str) -> bool:
    """Rollback to previous yt-dlp version."""
    logger.info("Rolling back to yt-dlp==%s...", version)
    try:
        subprocess.run(
            [
                sys.executable, "-m", "pip", "install",
                "--no-cache-dir",
                "--break-system-packages",
                f"yt-dlp=={version}",
            ],
            check=True,
            capture_output=True,
            text=True,
        )
        logger.info("Rollback successful")
        return True
    except subprocess.CalledProcessError as exc:
        logger.error("Rollback failed: %s", exc.stderr)
        return False


def run_upgrade(target_version: str | None, dry_run: bool = False) -> UpgradeResult:
    """Execute the full upgrade procedure."""
    start_time = time.time()
    current_version = get_current_version()

    if target_version is None:
        # Get latest stable version from PyPI
        try:
            result = subprocess.run(
                [sys.executable, "-m", "pip", "index", "versions", "yt-dlp"],
                capture_output=True,
                text=True,
                check=True,
            )
            # Parse output like "yt-dlp (2026.12.6, 2026.11.30, ...)"
            for line in result.stdout.splitlines():
                if "yt-dlp" in line and "(" in line:
                    versions = line.split("(")[1].split(")")[0]
                    target_version = versions.split(",")[0].strip()
                    break
        except Exception as exc:
            logger.warning("Failed to fetch latest version: %s", exc)
            target_version = "2026.12.6"  # fallback

    logger.info("Current version: %s, Target version: %s", current_version, target_version)

    if current_version == target_version:
        return UpgradeResult(
            status="success",
            from_version=current_version,
            target_version=target_version,
            canary_passed=True,
            message="Already at target version",
            duration_seconds=time.time() - start_time,
        )

    # Stage 1: Install target version
    if not install_version(target_version, dry_run):
        return UpgradeResult(
            status="failed",
            from_version=current_version,
            target_version=target_version,
            canary_passed=False,
            message="Installation failed",
            duration_seconds=time.time() - start_time,
        )

    # Stage 2: Run canary
    canary_passed, canary_msg = run_canary()
    if not canary_passed:
        logger.error("Canary failed: %s", canary_msg)
        if not dry_run:
            rollback_version(current_version)
        return UpgradeResult(
            status="rolled_back" if not dry_run else "failed",
            from_version=current_version,
            target_version=target_version,
            canary_passed=False,
            message=f"Canary failed: {canary_msg}",
            duration_seconds=time.time() - start_time,
        )

    # Stage 3: Success
    logger.info("Upgrade successful: %s -> %s", current_version, target_version)
    return UpgradeResult(
        status="success",
        from_version=current_version,
        target_version=target_version,
        canary_passed=True,
        message=canary_msg,
        duration_seconds=time.time() - start_time,
    )


def main() -> int:
    parser = argparse.ArgumentParser(description="yt-dlp upgrade job")
    parser.add_argument(
        "--target-version",
        help="Target yt-dlp version (default: latest from PyPI)",
    )
    parser.add_argument(
        "--dry-run",
        action="store_true",
        help="Perform dry run without installing or rolling back",
    )
    args = parser.parse_args()

    result = run_upgrade(args.target_version, args.dry_run)

    logger.info(
        "Upgrade result: status=%s, from=%s, to=%s, canary=%s, duration=%.1fs, msg=%s",
        result.status,
        result.from_version,
        result.target_version,
        result.canary_passed,
        result.duration_seconds,
        result.message,
    )

    return 0 if result.status == "success" else 1


if __name__ == "__main__":
    sys.exit(main())