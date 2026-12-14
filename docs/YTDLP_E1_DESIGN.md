# Cadence yt-dlp Search / Resolve / Stream — E1 Design

Status: **E1 only.** No runtime code in this deliverable.
Companion contract: `contracts/yt-dlp-v1.yaml` (OpenAPI 3.1, additive to existing routes).
Later deliverables: E2 extractor/search, E3 streaming+caches, E4 podcasts, E5 upgrade/Docker/health-notes, E6 Android.

> Placement rule: the personal-use compliance note lives in the README only. It is
> intentionally not reproduced in this doc, code, or replies. README creation is E5.

## 0. Relationship to existing code (decisions embedded, not silent redesign)

Existing state (`docs/STATE.md`, `backend-python/app/schemas/track.py`,
`backend-python/app/routers/{search,stream,podcasts,health}.py`,
`backend-python/app/services/range_proxy.py`) implements licensed-catalog /
RSS / YouTube-Data-API-v3-metadata paths and explicitly excludes yt-dlp proxying.

E1 therefore specifies **new additive `/v1` yt-dlp paths** and leaves existing
routes, schemas (`SearchResponse`, `StreamResolution`, `HealthResponse.data_api`),
and `AuthorizedRangeProxy` untouched until/if a migration is approved (see D8).
E2/E3 reuse patterns from `range_proxy.py` (bounded chunks, connect+idle timeouts,
resume-from-cursor) but must not silently widen that class to YouTube URLs:
a separate yt-dlp proxy service is created in E3 with its own host policy.

## 1. Verified grounding (checked 2026-12-11 against upstream `master`)

Sources: `yt_dlp/YoutubeDL.py` (param docstring), `yt_dlp/__init__.py`
(`validate_options`/`parse_options`), `yt_dlp/utils/_utils.py` (exceptions),
`yt_dlp/networking/exceptions.py`, `yt_dlp/extractor/common.py`
(`SearchInfoExtractor`, `_configuration_arg`), `yt_dlp/extractor/youtube/_search.py`,
`yt_dlp/version.py`, upstream `README.md` (Embedding / Dependencies / Format Selection).

### 1.1 Verified facts

| # | Fact | Source |
|---|------|--------|
| V1 | Library use: `from yt_dlp import YoutubeDL`; `ydl.extract_info(URL, download=False)`; `ydl.sanitize_info(info)` for JSON-serializable dict | README "Embedding examples" |
| V2 | `skip_download`: "Skip the actual download" | `YoutubeDL.py` docstring |
| V3 | `extract_flat`: `False`=always process (API default), `True`=never, `'in_playlist'`, `'discard'`, `'discard_in_playlist'` (CLI validate maps flat→discard variants) | docstring + `__init__.py:767ff` |
| V4 | `allowed_extractors`: "List of regexes to match against extractor names" | docstring; CLI default `['default']` (`__init__.py:838`) |
| V5 | `socket_timeout` (seconds), `quiet`, `no_warnings`, `cachedir` (`False` disables FS cache), `cookiefile` (filename or text stream), `http_headers` (dict), `simulate`, `postprocessors` (list of `{key, when?}` dicts; empty list = none), `progress_hooks`, `postprocessor_hooks` | docstring |
| V6 | `extractor_args` API shape: `params['extractor_args'][ie_key.lower()][key] -> list[str]` (values lower-cased unless `casesense=True` at call site) | `common.py:4057` `_configuration_arg` |
| V7 | `js_runtimes` API shape: `{runtime_lower: {'path': path_or_None}}`; CLI supported: deno (default-enabled), node, quickjs, bun | `__init__.py` parse_options; README `--js-runtimes` |
| V8 | Search: `SearchInfoExtractor._VALID_URL = f"{_SEARCH_KEY}(prefix\|[0-9]+\|all):{query}"`; `YoutubeSearchIE._SEARCH_KEY='ytsearch'`, `_SEARCH_PARAMS='EgIQAfABAQ=='` (videos only); `ytsearchN:query` / `ytsearch:query` | `common.py:4151ff`, `_search.py:8ff` |
| V9 | `YoutubeMusicSearchURLIE` matches `music.youtube.com/search?q=...` (+ `sp`/fragment sections: songs/albums/artists/playlists/videos); `YoutubeSearchURLIE` matches `youtube.com/results?search_query=...` | `_search.py:31ff,102ff` |
| V10 | Exceptions: `YoutubeDLError` (base), `ExtractorError`, `UnsupportedError`, `RegexNotFoundError`, `GeoRestrictedError`, `UserNotLive`, `DownloadError`, `UnavailableVideoError`, `ContentTooShortError`, `PostProcessingError` — in `yt_dlp/utils/_utils.py` (re-exported via `yt_dlp.utils` — E2 to confirm import path in pinned version). Networking: `RequestError`, `HTTPError`, `TransportError`, `IncompleteRead`, `SSLError` — `yt_dlp/networking/exceptions.py` | checked class list |
| V11 | YouTube extractor args (README "Extractor Arguments"): `player_client` (default `tv_samsung,visionos`; `tv_samsung` omitted without JS runtime; cookie logins change set), `po_token` format `CLIENT.CONTEXT+TOKEN` (contexts `gvs\|player\|subs`), `fetch_pot` (`always\|never\|auto`) | README:1867ff |
| V12 | Runtime deps: Python 3.11+; `ffmpeg`/`ffprobe` strongly recommended; **`yt-dlp-ejs` + a JS runtime (deno recommended, or node/bun/quickjs) required for full YouTube support** | README Dependencies |
| V13 | Pinned upstream `master` `__version__='2026.12.06'`; PyPI latest reports `2026.12.6` (normalization differs — see UNVERIFIED U1) | `version.py`; PyPI JSON |
| V14 | Info/format fields (README Output Template + Filtering/Sorting): info `id,title,duration,timestamp,upload_date,live_status` (`not_live\|is_live\|is_upcoming\|was_live\|post_live`), `is_live`, `availability` (`private\|premium_only\|...\|public`); format `acodec,vcodec` (`'none'` = absent), `abr,tbr` (kbps), `asr` (Hz), `ext`, `filesize,filesize_approx`, `format_id`, `url`, `http_headers` (per-format, extractor-set) | README:1350ff,1582ff,1624ff |

### 1.2 Explicitly NOT verified (do not treat as fact; see §8 UNVERIFIED table)

- `ytsearchdate*` — **not found** in `_search.py` at checked master (only `ytsearch`).
- `ignore_config` as a `YoutubeDL` param — **absent** from `YoutubeDL.py`; it is a
  CLI/parser option (`options.py --ignore-config`). Library-mode implication in §3.
- Dedicated exception classes for age-restriction / bot-check / PO-token / rate-limit
  — **not found**; only generic classes in V10. Mapping must use message inspection (E2).
- Exact `allowed_extractors` regex matching semantics (search vs fullmatch, `ie_key` vs `IE_NAME`).
- `extractor_args` API lists for `player_client`/`po_token` in pinned version (shape V6 verified; value lists per V11).
- Upstream URL expiry field — no `expires_at` in V14; derivation is design (§5.3), marked UNVERIFIED.
- `loudness`, `chapters` entry keys, `channels` per-format field name — partially evidenced only (see §5.2).

## 2. Module layout (planned; owner = deliverable that creates it)

```
backend-python/
  README.md                                   E5 (compliance note lives here only)
  Dockerfile                                  E5 (pin yt-dlp; JS runtime; ejs)
  pyproject.toml                              E2 (add pinned yt-dlp + extras), E5 (verify)
  app/
    config.py                                 E2 extend: single validated Settings (env, CADENCE_ prefix exists)
    main.py                                   E2/E5: register /v1 yt-dlp routers, lifespan pool/cache wiring
    schemas/
      ytdlp.py      NEW                       E2: ResolvedStream, SearchItem/Response, EpisodeItem, ErrorEnvelope, HealthExt
    routers/
      yt_search.py  NEW  /v1/search           E2
      yt_stream.py  NEW  /v1/stream/{id}      E3 (metadata_only in E2, media in E3)
      podcasts.py   EXTEND /v1/podcasts/{id}/episodes  E4 (existing /podcasts/* untouched)
      health.py     EXTEND /v1/health         E5 (additive `ytdlp` block; keep `data_api` block)
    services/
      ytdlp/
        __init__.py                           E2
        errors.py                             E2: TypedError enum + map_exception(exc)->TypedError (R5)
        validation.py                         E2: video_id/playlist_id/query/limit/kind/sort validators, canonical URL builders
        formats.py                            E2: audio-only filter + ranking (codec pref -> tier bitrate), integrity checks
        mapping.py                            E2: info_dict -> ResolvedStream/SearchItem/EpisodeItem (sanitize first)
        client.py                             E2: sync YoutubeDL wrapper, sandboxed opts (§3), no disk/write flags off
        worker.py                             E2: ProcessPoolExecutor wrapper, per-request timeout, single-flight registry
        search.py                             E2: ytsearch construction (§4), result mapping, kind inference
        resolve.py                            E2: resolve(video_id,kind,quality,accept_codecs) -> ResolvedStream(+private upstream fields)
      ytdlp_proxy.py  NEW                     E3: Range proxy over resolved upstream (adapt range_proxy patterns, new class)
      cache/
        resolve_cache.py                      E3: TTL from expires_at-margin; Redis-if-configured else in-memory (existing BackendStorage pattern)
        search_cache.py                       E2/E3: short TTL, key=hash(normalized q,kind,sort,limit)
        audio_cache.py                        E3 optional: chunked, atomic commit, LRU size cap
      podcast_poll.py NEW                     E4: polite scheduler + jitter (APScheduler? UNVERIFIED lib choice — prefer stdlib asyncio loop task in E4 instead of new dep)
    ops/
      canary.py                               E5: manual live smoke (search+resolve music + long podcast)
      upgrade.py                              E5: staging install -> canary -> atomic swap/rollback
  tests/
    fixtures/ytdlp/                           E2: sanitized recorded info_dicts (search, formats opus/aac, chapters, live, private...)
    test_ytdlp_validation.py                  E2
    test_ytdlp_search_mapping.py              E2
    test_ytdlp_formats.py                     E2
    test_ytdlp_errors.py                      E2 (fake exceptions of verified classes)
    test_ytdlp_worker_singleflight.py         E2
    test_ytdlp_range_proxy.py                 E3 (fake upstream HTTP server, no live YT)
    test_ytdlp_expiry_reresolve.py            E3
    test_ytdlp_podcast_episodes.py            E4
    test_ytdlp_upgrade_rollback.py            E5 (simulated failing version)
contracts/
  yt-dlp-v1.yaml                              E1: OpenAPI for new paths (this deliverable)
app/src/... (Android)                         E6: Retrofit + Media3 DataSource (no E1 code)
```

## 3. Sandboxed extraction options (E2 implements; values from Settings)

Library mode never invokes CLI parsing, so config files / `--config-locations` /
aliases / presets are not loaded by construction (V-note §1.2). Defense-in-depth:
worker runs with `cwd`=empty temp dir, `HOME` unset/minimal in process env (E2 spike
to confirm no extractor reads config from disk in library mode — UNVERIFIED U7).

```python
opts = {
  "skip_download": True,            # V2; extract_info(url, download=False) also passed
  "quiet": True, "no_warnings": True,
  "allowed_extractors": ["^youtube(?::.*)?$"],   # DESIGN; regex semantics UNVERIFIED U3
  "extract_flat": True,             # search/episodes; False for single-video resolve
  "socket_timeout": settings.ytdlp_socket_timeout_s,
  "postprocessors": [], "progress_hooks": [], "postprocessor_hooks": [],
  "cachedir": False,
  "writedescription": False, "writeinfojson": False, "writethumbnail": False,
  "writesubtitles": False, "writeautomaticsub": False, "getcomments": False,
  "cookiefile": settings.ytdlp_cookie_file or None,   # E5/D3 decision; never logged
  "js_runtimes": {"deno": {"path": None}},            # V7 shape; runtime per D1
  "extractor_args": {"youtube": {"player_client": [...]}},  # V6/V11; values per D2, UNVERIFIED U4
  "logger": _RedactingLogger(),     # implements debug/info/warning/error per docstring; strips URLs/tokens
}
```
Not set: `format` selector (ranking done post-extraction on `formats[]`, R2),
`simulate` (effect on `formats[]` UNVERIFIED U5 — E2 spike decides), `ignoreerrors=False`
(default API; errors must surface, not be swallowed).

**Worker pool:** `concurrent.futures.ProcessPoolExecutor(max_workers=settings.ytdlp_workers)`
(bounds: CPU count, default 2, hard cap 8 — design values). Async callers use
`loop.run_in_executor`; per-request `asyncio.wait_for(..., timeout=settings.ytdlp_request_timeout_s)`.
Timeout of a process-bound future cannot kill the worker reliably → policy: mark pool
degraded, recycle pool (shutdown+recreate) after N timeouts (E2 decides threshold;
exact kill semantics UNVERIFIED U6). Single-flight: in-process `dict[key, asyncio.Task]`
guarded by a lock; key=`video_id|kind|quality|codecs` (resolve) or
`hash(normalized_query,kind,sort,limit)` (search). Results pass through
`ydl.sanitize_info()` in-worker so only plain dicts cross the process boundary.

## 4. Search construction (E2)

Canonical forms (server-built only; client `q` is data, never a URL/prefix):
`f"ytsearch{limit}:{normalized_q}"` (V8) for `kind=all|podcast`, and for `kind=music`
either same `ytsearch` + post-filter, or a `music.youtube.com/search?q=` URL built
server-side with `urllib.parse.quote_plus` (V9 `YoutubeMusicSearchURLIE`).
Choice is **D6** (needs live-spike evidence in E5 canary; E2 ships `ytsearch` + post-filter
as the conservative default because its contract is verified).

`sort=recent`: `ytsearchdate` is UNVERIFIED/absent (§1.2). E1 contract reserves the
parameter; E2 must either (a) verify a date-sorted extractor at the pinned version in
`yt_dlp/extractor/youtube/_search.py`, or (b) return `sort` unsupported error, or
(c) sort by `timestamp` when flat entries carry it (flat entries may lack it — U8).
Default `sort=relevance`.

Flat search entries are `url`-type dicts: map `id→video_id|playlist_id` defensively via
validation regexes (drop, don't error, on unparseable entries, but count in metrics);
`title`, `channel|uploader→channel_or_author`, `duration`, `timestamp|upload_date→published_at`,
`thumbnails[]→thumbnail_url` (metadata-only passthrough of the extractor URL is a
decision **D5**: default metadata-only `null` unless proxying approved; never log it).
`result_type`/`kind` inference (heuristic, E2): playlist-like entries (`_type=playlist`
or playlist id) → `playlist|show`; duration ≥ 1200s + podcast kind filter → `episode|podcast`;
else `track|music`. Heuristics are ours, not yt-dlp facts — fixtures pin behaviour.

## 5. Resolution & format ranking (E2)

### 5.1 Audio-only filter
Keep formats where `acodec not in (None,'none')` **and** `vcodec in (None,'none')`
(V14) and a non-empty `url` exists. No fallback to muxed/video formats → `NoAudioFormat`.

### 5.2 Ranking policy (design values; `accept_codecs` client param overrides codec order)
1. Codec preference: client `accept_codecs` order if given, else `[opus, aac(m4a/mp4a), vorbis, mp3, ...]`
   matched on `acodec` prefix (`opus`, `mp4a.40.*`→aac). Unknown codecs rank last, never excluded solely for codec.
2. Bitrate closeness to tier target (kbps, design): `low=64, normal=128, high=192`,
   `best=+inf (max abr)`. Defaults: music→`high`, podcast→`low` (R2).
3. Tie-break: `filesize` known > approx > unknown; then `format_id` (stable).
Abr missing → estimate from `filesize/duration` (V14 fields) else rank last.

### 5.3 `ResolvedStream` mapping (private upstream fields never leave server)
`video_id=id` (re-validated == requested), `codec=acodec` (split `.`), `container=ext`,
`bitrate_kbps=abr|tbr|filesize-estimate`, `sample_rate=asr`, `channels` (UNVERIFIED field — probe fixtures, U9),
`duration_s=duration`, `content_length=filesize|filesize_approx`,
`loudness` (UNVERIFIED source field; U9 — null until fixture proves it),
`chapters[]={title,start_time,end_time}` (keys UNVERIFIED U9; null→`null` vs `[]` decided E2),
`resolver_version=yt_dlp.version.__version__` (V13; import path verified in E2),
`resolved_at=now UTC`.
Integrity rejects (typed errors): `is_live|live_status in {is_live,is_upcoming,post_live}` → `LiveStream`;
`availability=private` → `Private`; `duration<=0` or estimated bytes < 50% of
`duration*abr/8` → `Unavailable` (preview/clip guard; 50% is design threshold, E2 tests pin it).
`expires_at`: **design** — parse `expire`/`expires` epoch query param from chosen format
`url` if present, else `resolved_at + settings.ytdlp_resolved_ttl_s` (default 18000s design,
U2). Cache TTL = `expires_at − margin(300s design)`, floored ≥60s.

## 6. Streaming & caches (E3, specified here for contract completeness)

`HEAD|GET /v1/stream/{video_id}` proxies only the server-resolved URL + its
`http_headers` (V14, server-side only, never returned/logged). Exact single-range
`206/Content-Range/Content-Length/Accept-Ranges`, `416` on unsatisfiable, bounded
upstream range chunks, resume-from-last-byte, connect+idle timeouts only (no total
deadline), `403`/expiry mid-stream → invalidate cache, re-resolve **once**, resume.
Throttling: bounded successive ranges are the default strategy (verify need in E3
fake-upstream tests; do not claim upstream throttles unbounded reads as fact).

## 7. Error taxonomy (R5; HTTP + envelope in contract)

Envelope (all `/v1` yt-dlp errors): `{code, message, recovery_action, retryable, request_id}`.
`message` is user-safe; raw yt-dlp msg goes to redacted server log only (hash of query, no URL).

| code | HTTP | retryable | recovery_action (client) | Primary mapping (E2) |
|---|---|---|---|---|
| `Unavailable` | 404 | no | show "not available", remove from queue | `UnavailableVideoError`, `ExtractorError(expected=True)` w/ unavailable/private markers → split below |
| `Private` | 403 | no | show "private video" | `availability=private` or msg contains `private` (U10) |
| `AgeRestricted` | 403 | no | "sign-in/cookies required" (if cookies enabled) | msg `age-restricted`/`sign in to confirm` (U10) |
| `GeoBlocked` | 403 | no | "not available in your region" | `GeoRestrictedError` (V10) |
| `RateLimited` | 429 | yes (backoff+jitter) | auto-retry later | msg `429\|too many requests\|rate` + `HTTPError` 429 (U10) |
| `BotCheck` | 503 | yes | "temporarily blocked, retry later" | msg `bot\|captcha\|sign in to confirm you` (U10) |
| `PoTokenRequired` | 503 | no* | "backend needs PO-token provider" (D2) | msg `po token\|missing a pot` (U10); *retryable only after config fix |
| `ExtractorOutdated` | 503 | no | **distinct "backend needs update" state** | msg `please update\|outdated\|no formats found` + `UnsupportedError` on youtube.com (U10) |
| `NoAudioFormat` | 422 | no | "no audio-only stream" | §5.1 empty after filter |
| `LiveStream` | 422 | no | "live streams not supported" | §5.3 live fields (V14) |
| `Network` | 502 | yes | auto-retry | `TransportError` family, `DownloadError` w/ network cause |
| `Timeout` | 504 | yes | auto-retry | worker timeout (§3), `socket_timeout` |
| `Unknown` | 500 | no | generic retry button | catch-all `YoutubeDLError`/`Exception` |
| `InvalidInput` | 400 | no | fix input (dev-facing) | validation failures (bad id/query/raw URL) |

Exponential backoff (E2, transient only: `RateLimited,BotCheck,Network,Timeout`):
base 0.5s ×2^n + jitter, ≤3 attempts, caps from Settings. Message-pattern rules are
UNVERIFIED (U10) until pinned-version fixtures/canary confirm today's strings.

## 8. UNVERIFIED table

| ID | Item | Check in | Blocks |
|---|---|---|---|
| U1 | Exact pip pin string (`2026.12.06` vs `2026.12.6`) + extras (`yt-dlp[pin]`? ejs package name/version) | PyPI metadata + `pip install` in E5 image build | E5 pin |
| U2 | Upstream URL expiry param name/semantics (`expire` is design assumption) | E2 fixture formats + E5 canary; fallback TTL §5.3 | E3 cache TTL |
| U3 | `allowed_extractors` regex semantics (match vs search; keys are `ie_key`s like `youtube:search`?) | `yt_dlp/YoutubeDL.py` extraction loop in pinned source | E2 sandbox correctness |
| U4 | `player_client` default/value list effect in pinned version; `po_token` casesense handling (V6 lowercases!) | README Extractor Arguments + `yt_dlp/extractor/youtube/` config-arg call sites at pin | D2 |
| U5 | `simulate=True` effect on `formats[]` presence | E2 spike with fixture (library, recorded) | E2 opts |
| U6 | Killing/recycling a hung ProcessPool worker; `ProcessPoolExecutor` broken-pool behaviour | E2 timeout tests | E2 worker |
| U7 | Library-mode reads of host config (`~/.config/yt-dlp`) / plugins | `YoutubeDL.__init__` + `__init__.py` (config loading is CLI-side — verify) | E2 sandbox claim |
| U8 | Flat-entry field availability (`duration,timestamp,thumbnails,channel`) per extractor | E2 fixtures from `_search.py` test dicts + canary capture (sanitized) | E2 search mapping/sort |
| U9 | `loudness`, `channels`, chapter entry keys, `filesize` on audio formats | E2 fixtures (`-j` shape documented in README tip) | E2 mapping |
| U10 | Error message substrings for age/bot/PO/rate-limit/outdated | Pinned-version extractor source + E5 canary failure captures | E2 error map accuracy |
| U11 | `ytsearchdate` existence/semantics | `_search.py` + extractor registry at pin (absent at checked master) | `sort=recent` |
| U12 | Playlist-ID universe for `/v1/podcasts/{id}/episodes` (`PL…`, `UU…` uploads, `OLAK…` albums) | E4 fixtures/canary | E4 validation |
| U13 | PO-token provider mechanism (plugin? `youtubepot-*` packages? external service?) — README shows `youtubepot-webpo` extractor-arg section exists | `yt_dlp/extractor/youtube/pot/` at pin + wiki EJS/POT pages | D2/E5 |
| U14 | JS runtime binary availability/packaging (deno in `python:3.12-slim`) | E5 Docker build | E5 |
| U15 | `sanitize_info` stripping `url/http_headers`? (must re-attach chosen format server-side regardless — never expose) | `YoutubeDL.sanitize_info` source at pin | E2/E3 |

## 9. Decisions needed from user (no guessing)

- **D1 JS runtime:** bundle **deno** (upstream recommended, V12) vs node vs none (degraded
  clients, V11)? Denoo changes `tv_samsung` availability → affects formats/PO needs.
- **D2 PO token:** (a) choose clients that work without PO token where possible,
  (b) configure a PO-token provider plugin/service (U13), or (c) accept `PoTokenRequired`
  failures? Provider choice + credential handling undecided. Recommend spike in E5 canary first.
- **D3 Cookies:** opt-in `cookiefile` from env/secret path (E5) enables age-restricted
  paths but risks account flags/bans and credential leakage if mishandled; cookies are
  never committed/logged. Default off. User must explicitly enable + supply file.
- **D4 Backend auth & reachability:** shared bearer token (`CADENCE_YTDLP_API_TOKEN`)?
  HTTPS termination (reverse proxy / Tailscale / plain LAN + tunnel)? `[SERVER_HOST_NOTES]`
  placeholder required for E5/E6 (host, port, TLS, phone network path).
- **D5 Thumbnails:** metadata-only URL passthrough vs server-proxied/redacted vs omit.
- **D6 Music search:** `ytsearch`+post-filter (verified, E2 default) vs Music-search URL
  extractor (V9, needs canary evidence) vs both behind kind.
- **D7 Pin channel:** stable pin (V13) vs nightly `--pre` (fresher fixes, regression risk) — E5 upgrade job assumes stable→newer stable.
- **D8 Coexistence:** keep existing licensed/RSS/Data-API routes alongside yt-dlp `/v1`
  (E1 assumption) or migrate `search`/`stream` routers onto yt-dlp (breaking)? E1 assumes additive.
- **D9 Search sort:** `relevance` only until U11 resolved, or drop `sort` param entirely?

## 10. Config (single validated module, E2 extends `app/config.py`)

All `CADENCE_` env-prefixed (existing pattern), secrets `repr=False`, never logged:
`YTDLP_ENABLED, YTDLP_VERSION_EXPECTED, YTDLP_WORKERS, YTDLP_REQUEST_TIMEOUT_S,
YTDLP_SOCKET_TIMEOUT_S, YTDLP_COOKIE_FILE, YTDLP_JS_RUNTIME, YTDLP_PLAYER_CLIENTS,
YTDLP_PO_TOKEN (secret, if D2b), YTDLP_RESOLVED_TTL_S, YTDLP_CACHE_MARGIN_S,
YTDLP_SEARCH_TTL_S, YTDLP_AUDIO_CACHE_DIR/MAX_BYTES, YTDLP_API_TOKEN (D4)`.
Validation: workers 1..8, timeouts >0, TTLs sane ranges; startup fails fast on invalid.

## 11. Observability (E2–E5 implement; contract: structured logs, no secrets)

Log fields: `video_id` or `query_hash` (sha256[:16] of normalized query), `resolver_version`,
stage timings (`validate,extract,rank,proxy`), `error_code`, `bytes_proxied`.
Existing `_SensitiveLogRedactionFilter` in `main.py` + `url_security.redact_sensitive_text`
are reused/extended. Metrics counters: `search_latency, resolve_latency,
cache_hits{search,resolve,audio}, errors_by_code` (in-process dict + `/v1/health` snapshot E5).

## 12. E1 self-check

Design-only deliverable; no unverified API above is stated as fact (V-items cited,
U-items gated); no secrets; compliance note not reproduced (README/E5).
