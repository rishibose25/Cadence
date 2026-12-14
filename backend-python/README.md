# Cadence Backend

Provider-based FastAPI catalog coordination, publisher podcast RSS/Atom feeds, MusicFilter backend, and yt-dlp search/resolve/stream for Cadence.

## Overview

This backend serves the Cadence Android music/podcast player. It provides:

- **Licensed catalog coordination** — coordinates with authorized audio providers
- **Publisher podcast feeds** — RSS/Atom feed ingestion for publisher podcasts
- **YouTube Data API v3** — official metadata backbone (never shipped in APK)
- **MusicFilter** — policy owner for music/audio filtering
- **yt-dlp search/resolve/stream** — self-hosted YouTube audio extraction (E2-E4)

## yt-dlp Compliance Note

**This software includes yt-dlp integration for personal, self-hosted use only.**

- The yt-dlp functionality is designed for **personal, non-commercial use** on self-hosted infrastructure.
- It accesses YouTube content through the same public web endpoints that any browser uses.
- No YouTube API keys, InnerTube tokens, or PO tokens are bundled or required for basic operation.
- Users are responsible for complying with YouTube's Terms of Service and applicable laws in their jurisdiction.
- Commercial redistribution, public hosting, or use that violates YouTube ToS is **not permitted**.
- This is a personal project; the authors assume no liability for misuse.

If you are a rights holder and believe this software infringes your rights, please contact the maintainers.

## Architecture

```
┌─────────────────────────────────────────────────────────────┐
│                    Cadence Backend                           │
├─────────────────────────────────────────────────────────────┤
│  ┌─────────────┐  ┌─────────────┐  ┌─────────────────────┐  │
│  │  Licensed   │  │  Publisher  │  │   YouTube Data      │  │
│  │  Catalog    │  │  Podcasts   │  │   API v3 (metadata) │  │
│  └─────────────┘  └─────────────┘  └─────────────────────┘  │
│                                                         │     │
│  ┌─────────────────────────────────────────────────────┐  │
│  │              yt-dlp Service (E2-E4)                  │  │
│  │  ┌────────┐ ┌────────┐ ┌────────┐ ┌──────────────┐  │  │
│  │  │ Search │ │ Resolve│ │ Stream │ │   Caches     │  │  │
│  │  │ (ytsearch)│ │(metadata)│ │(Range proxy)│ │(Redis/mem) │  │  │
│  │  └────────┘ └────────┘ └────────┘ └──────────────┘  │  │
│  └─────────────────────────────────────────────────────┘  │
└─────────────────────────────────────────────────────────────┘
```

### yt-dlp Components (E2-E4)

| Component | Description |
|-----------|-------------|
| **Search** | `GET /v1/search` — ytsearch prefix, kind inference (music/podcast) |
| **Resolve** | `GET /v1/stream/{id}?metadata_only=true` — format selection, integrity checks |
| **Stream** | `GET /v1/stream/{id}` — Range-accurate audio proxy, resume support |
| **Podcasts** | `GET /v1/podcasts/{id}/episodes` — flat playlist extraction |
| **Caches** | Search (180s TTL), Resolve (expiry-aware TTL), optional audio chunk cache |
| **Worker Pool** | ProcessPoolExecutor isolation, single-flight dedup, timeout recycle |

## Configuration

All configuration via environment variables with `CADENCE_` prefix:

```bash
# yt-dlp settings
CADENCE_YTDLP_ENABLED=true
CADENCE_YTDLP_VERSION_EXPECTED=2026.12.6
CADENCE_YTDLP_WORKERS=2
CADENCE_YTDLP_REQUEST_TIMEOUT_S=15.0
CADENCE_YTDLP_SOCKET_TIMEOUT_S=10.0
CADENCE_YTDLP_COOKIE_FILE=          # Optional: for age-restricted (opt-in)
CADENCE_YTDLP_JS_RUNTIME=deno       # deno | node | bun | quickjs | none
CADENCE_YTDLP_PLAYER_CLIENTS=tv_samsung,visionos
CADENCE_YTDLP_PO_TOKEN=             # Optional: Proof-of-Origin token (secret)
CADENCE_YTDLP_RESOLVED_TTL_S=18000
CADENCE_YTDLP_CACHE_MARGIN_S=300
CADENCE_YTDLP_SEARCH_TTL_S=180
CADENCE_YTDLP_AUDIO_CACHE_DIR=/app/cache/audio
CADENCE_YTDLP_AUDIO_CACHE_MAX_BYTES=0
CADENCE_YTDLP_API_TOKEN=            # Backend auth token (if exposed publicly)
```

Secrets (`COOKIE_FILE`, `PO_TOKEN`, `API_TOKEN`) are never logged (repr=False).

## API Endpoints

### yt-dlp (additive `/v1` paths)

| Method | Path | Description |
|--------|------|-------------|
| GET | `/v1/search` | Search YouTube (ytsearch) |
| GET | `/v1/stream/{video_id}` | Resolve metadata (`?metadata_only=true`) or stream audio |
| HEAD | `/v1/stream/{video_id}` | Probe for Range playback |
| GET | `/v1/podcasts/{playlist_id}/episodes` | List podcast episodes |
| GET | `/v1/health` | Health check (includes `ytdlp` block) |

### Error Envelope (all `/v1` yt-dlp errors)

```json
{
  "code": "ExtractorOutdated|RateLimited|GeoBlocked|...",
  "message": "User-safe message",
  "recovery_action": "open_backend_update_notice|retry_later|...",
  "retryable": true,
  "request_id": "req_abc123"
}
```

## Development

### Requirements

- Python 3.11+
- ffmpeg/ffprobe (required for yt-dlp post-processing)
- deno (recommended JS runtime for full YouTube support)

### Install

```bash
pip install -e ".[dev,ytdlp]" --break-system-packages
```

### Run Tests

```bash
# All ytdlp tests
pytest tests/test_ytdlp*.py -v

# Specific test modules
pytest tests/test_ytdlp_validation.py -v
pytest tests/test_ytdlp_formats.py -v
pytest tests/test_ytdlp_mapping.py -v
pytest tests/test_ytdlp_errors.py -v
pytest tests/test_ytdlp_worker_singleflight.py -v
pytest tests/test_ytdlp_search_mapping.py -v
pytest tests/test_ytdlp_cache.py -v
pytest tests/test_ytdlp_range_proxy.py -v
pytest tests/test_ytdlp_expiry_reresolve.py -v
pytest tests/test_ytdlp_podcast_episodes.py -v
```

### Run Server

```bash
uvicorn app.main:app --host 0.0.0.0 --port 8000 --reload
```

### Run Canary

```bash
python -m app.ops.canary --verbose
```

### Run Upgrade

```bash
python -m app.ops.upgrade --target-version 2026.12.6
# Or for dry run
python -m app.ops.upgrade --dry-run
```

## Docker

```bash
# Build
docker build -t cadence-backend .

# Run
docker run -d \
  -p 8000:8000 \
  -e CADENCE_YTDLP_ENABLED=true \
  -e CADENCE_REDIS_URL=redis://redis:6379 \
  -e CADENCE_DATABASE_URL=postgresql+asyncpg://user:pass@db/cadence \
  cadence-backend
```

## Deployment Notes

- **Reverse proxy required** for HTTPS termination (nginx, Caddy, Traefik)
- **Redis** recommended for cache persistence across restarts
- **PostgreSQL** optional (for catalog metadata persistence)
- **Never expose directly to internet** without authentication (use `CADENCE_YTDLP_API_TOKEN` or VPN/Tailscale)
- **Monitor** `/v1/health` for `ytdlp.workers_busy`, cache sizes, and `ytdlp.enabled`

## License

GPL-3.0-or-later

This project includes yt-dlp (Unlicense) and other open-source dependencies.
See `LICENSE` and `NOTICE` files for details.