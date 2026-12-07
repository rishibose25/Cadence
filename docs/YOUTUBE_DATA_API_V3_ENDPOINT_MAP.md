# YouTube Data API v3 Endpoint Map & Quota Reference (D1)

Last verified: 2026-12-06 against Google Developers YouTube Data API v3 reference documentation (`https://developers.google.com/youtube/v3/`).

> **Strict Boundary**: The YouTube Data API v3 is used **exclusively for metadata** on the Python FastAPI backend. It never provides audio streams, playback URLs, or download sources. The API key lives only on the server (restricted to YouTube Data API v3 and server egress IP) and never ships in the Android APK.

---

## 1. Endpoint Verification Matrix

### Music Endpoints

| Endpoint | Parts / Parameters | Quota Cost | Max Items / Pagination | Verification Status | Cadence Usage |
| :--- | :--- | :--- | :--- | :--- | :--- |
| `GET /youtube/v3/videos` (`videos.list` by ID) | `part=snippet,contentDetails,status,topicDetails`, `id=<csv>` | **1 unit** per call (part selection does not multiply cost) | **Max 50 IDs** per comma-separated `id` request (`id`, `chart`, `myRating` are mutually exclusive) | **VERIFIED** | Authoritative batch enrichment: ISO 8601 duration, `regionRestriction`, live/upcoming status, privacy/upload status, category, topics, exact display title & thumbnails. |
| `GET /youtube/v3/videoCategories` (`videoCategories.list`) | `part=snippet`, `regionCode=<ISO2>` or `id=10` | **1 unit** per call | Full regional category list; Music category ID = **`10`** (`snippet.assignable`) | **VERIFIED** | Confirm Music category availability per OOBE region (`10` = Music); cached long-term in Redis. |
| `GET /youtube/v3/videos` (`videos.list` charts) | `part=snippet,contentDetails,status,topicDetails`, `chart=mostPopular`, `videoCategoryId=10`, `regionCode=<ISO2>` | **1 unit** per page | `maxResults` `1..50`, `pageToken` / `nextPageToken` (each page incurs 1 unit) | **VERIFIED** | Regional Music charts driven by user's OOBE region (D3), cached in Redis. |
| `GET /youtube/v3/playlists` (`playlists.list`) | `part=snippet,contentDetails,status`, `id=<csv>` or `channelId=<id>` | **1 unit** per call/page | Up to 50 IDs or `maxResults` `0..50` + `pageToken` | **VERIFIED** | Playlist/album container metadata, item counts, privacy status, and `status.podcastStatus`. |
| `GET /youtube/v3/playlistItems` (`playlistItems.list`) | `part=snippet,contentDetails,status`, `playlistId=<id>` | **1 unit** per page | `maxResults` `0..50` + `pageToken` / `nextPageToken` | **VERIFIED** | Playlist, album, and channel uploads item enumeration (1 unit/page), followed by batched `videos.list` for durations. |
| `GET /youtube/v3/channels` (`channels.list`) | `part=snippet,contentDetails,topicDetails`, `id=<csv>` | **1 unit** per call | Up to 50 IDs; returns `contentDetails.relatedPlaylists.uploads` | **VERIFIED** | Artist channel metadata and official uploads playlist ID (`relatedPlaylists.uploads`). |
| `GET /youtube/v3/search` (`search.list`) | `part=snippet`, `q=<query>`, `type=video\|playlist\|channel`, optional `videoCategoryId`, `regionCode` | **Scarce**: dedicated default limit of **100 calls/day** under Google's split-bucket model (or **100 units/call** in classic calculator); each page incurs another call | `maxResults` `0..50`, `pageToken`, ~**500-result** practical ceiling per query | **VERIFIED** | **Never** called per keystroke or for typeahead. Explicit "Search with official API" or fallback when InnerTube fails (`search_primary`). |

### Podcast Endpoints

| Endpoint | Parts / Parameters | Quota Cost | Verified Details | Verification Status | Cadence Usage |
| :--- | :--- | :--- | :--- | :--- | :--- |
| `GET /youtube/v3/playlists` (`playlists.list`) | `part=snippet,contentDetails,status` | **1 unit** per call/page | `status.podcastStatus` property exists on Playlist resource (`enabled` / `disabled`; writable via `playlists.update` with 1:1 square artwork, readable in `status`). | **VERIFIED** | Identify podcast-designated show playlists and retrieve exact show title/thumbnails/item count. |
| `GET /youtube/v3/playlistItems` (`playlistItems.list`) | `part=snippet,contentDetails,status`, `playlistId=<showPlaylistId>` | **1 unit** per page | `maxResults` `0..50` + `pageToken` | **VERIFIED** | Enumerate show episodes and power the budgeted podcast new-episode polling job (D4). |
| `GET /youtube/v3/channels` (`channels.list`) | `part=snippet,contentDetails` | **1 unit** per call | Host channel title, thumbnails, and `relatedPlaylists.uploads` | **VERIFIED** | Podcast show host metadata. |
| `GET /youtube/v3/videos` (`videos.list`) | `part=snippet,contentDetails,status,topicDetails`, `id=<csv up to 50>` | **1 unit** per batch (≤ 50 IDs) | Authoritative episode durations (`PT1H42M10S`), region restrictions, live/upcoming state | **VERIFIED** | Batch-hydrate episode durations and full-length validation bounds. |

### Verified NOT Available via YouTube Data API v3

| Capability | Status | Official Reference Finding | Cadence Owner |
| :--- | :--- | :--- | :--- |
| Related videos / Radio (`search.list?relatedToVideoId=...`) | **VERIFIED NOT AVAILABLE** | `relatedToVideoId` parameter was deprecated and removed by YouTube; requests using it fail. | InnerTube / Last.fm similar-artist recommendations. |
| Dedicated podcast browse / discovery directory beyond playlists | **VERIFIED NOT AVAILABLE** | No dedicated podcast discovery endpoint exists in Data API v3; shows are represented as playlists (`status.podcastStatus`) or creator uploads across Music (`10`), Entertainment (`24`), Education (`27`), etc. | InnerTube podcast show browse + Publisher RSS/Atom feeds + Data API playlist hydration. |
| Official song lyrics | **VERIFIED NOT AVAILABLE** | No lyrics resource exists in Data API v3 (captions require creator OAuth and are timed subtitles, not licensed song lyrics). | LRCLIB & local `.lrc` files. |

---

## 2. Verified Protocol & Quota Mechanics

| Mechanism | Verified Rule | Verification Status |
| :--- | :--- | :--- |
| **Max IDs per `videos.list`** | **50** comma-separated video IDs per request (`MAX_IDS_PER_REQUEST = 50`). | **VERIFIED** |
| **ISO 8601 duration (`contentDetails.duration`)** | Standard ISO 8601 duration (`PT4M13S`, `PT1H2M3S`, `P1DT2H0M5S`). Live broadcasts return `P0D` (zero duration) or omit duration while live/upcoming. | **VERIFIED** |
| **`regionRestriction` semantics** | Inside `contentDetails.regionRestriction`: if `allowed` is present (non-empty ISO 3166-1 alpha-2 list), **only** listed regions are allowed (every unlisted region is blocked). If `blocked` is present, any listed region is blocked. | **VERIFIED** |
| **Live / upcoming status** | `snippet.liveBroadcastContent` returns `"live"`, `"upcoming"`, or `"none"`; `status.privacyStatus` (`public`, `unlisted`, `private`) and `status.uploadStatus` (`processed`, `uploaded`, `rejected`, `failed`, `deleted`). | **VERIFIED** |
| **Quota bucket structure & reset** | Default Google Cloud allocation: **10,000 units/day** general pool + dedicated **100 calls/day** `search.list` bucket (and 100/day `videos.insert`). Pagination charges full method cost on every page. Invalid requests consume at least **1 unit**. Resets daily at **midnight Pacific Time (`America/Los_Angeles`)**. | **VERIFIED** |
| **Live key end-to-end verification** | Live HTTP round-trip against a provisioned Google Cloud API key and real `search.list` 500-item paging boundary in production. | **UNVERIFIED** (no live Google Cloud API key in CI/build container; unit tests use recorded sanitized fixtures) |
