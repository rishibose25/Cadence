import hashlib
import re
import xml.etree.ElementTree as ET
from urllib.parse import urlparse

import httpx

from app.schemas.track import (
    PodcastEpisodeItem,
    PodcastShowDetailResponse,
    SourceType,
)
from app.services.catalog_source import CatalogSourceUnavailable
from app.services.url_security import (
    InvalidPlaybackHostError,
    redact_sensitive_text,
    validate_public_https_url,
)

MAX_FEED_BYTES = 2 * 1024 * 1024  # 2 MB cap to protect against oversized XML feeds
_ITUNES_NS = "http://www.itunes.com/dtds/podcast-1.0.dtd"
_ATOM_NS = "http://www.w3.org/2005/Atom"
_AUDIO_EXTENSIONS = (".mp3", ".m4a", ".aac", ".ogg", ".opus", ".flac", ".wav")
_UNSAFE_XML_DECL = re.compile(r"<!\s*(DOCTYPE|ENTITY)\b", re.IGNORECASE)


def parse_podcast_duration_seconds(raw: str | None) -> int | None:
    """Parses RSS/iTunes duration strings ('HH:MM:SS', 'MM:SS', or integer seconds)."""
    if not raw:
        return None
    cleaned = raw.strip()
    if not cleaned:
        return None
    if cleaned.isdigit():
        secs = int(cleaned)
        return secs if secs >= 0 else None
    parts = cleaned.split(":")
    if all(p.strip().isdigit() for p in parts):
        nums = [int(p.strip()) for p in parts]
        if len(nums) == 3:
            return nums[0] * 3600 + nums[1] * 60 + nums[2]
        if len(nums) == 2:
            return nums[0] * 60 + nums[1]
    return None


def is_audio_enclosure(mime_type: str | None, url: str) -> bool:
    """Returns True only for audio enclosures (rejecting video feeds/enclosures)."""
    mime = (mime_type or "").strip().lower()
    if mime.startswith("video/"):
        return False
    if mime.startswith("audio/"):
        return True
    path = (urlparse(url).path or "").lower()
    return any(path.endswith(ext) for ext in _AUDIO_EXTENSIONS)


def _stable_feed_id(prefix: str, value: str) -> str:
    digest = hashlib.sha256(value.encode("utf-8")).hexdigest()[:16]
    return f"{prefix}:{digest}"


def _child_text(element: ET.Element, *tag_names: str) -> str | None:
    for tag in tag_names:
        found = element.find(tag)
        if found is not None and found.text and found.text.strip():
            return found.text.strip()
    return None


def parse_podcast_feed_xml(
    xml_text: str,
    feed_url: str,
    limit: int = 30,
) -> PodcastShowDetailResponse:
    """Parses a publisher-provided RSS 2.0 or Atom podcast feed into PodcastShowDetailResponse.

    Only audio enclosures with valid public HTTPS URLs are mapped to `PodcastEpisodeItem.audio_feed_url`.
    """
    validated_feed_url = validate_public_https_url(feed_url, label="Podcast feed URL")
    if len(xml_text.encode("utf-8")) > MAX_FEED_BYTES:
        raise ValueError("Podcast feed exceeds maximum allowed size (2 MB).")
    if _UNSAFE_XML_DECL.search(xml_text):
        raise ValueError("Podcast XML contains disallowed DOCTYPE or ENTITY declarations.")

    try:
        root = ET.fromstring(xml_text)
    except ET.ParseError as exc:
        raise ValueError(f"Malformed podcast XML feed: {exc}") from exc

    show_id = _stable_feed_id("rss_show", validated_feed_url)
    root_tag = root.tag.lower()

    if root_tag.endswith("feed"):
        return _parse_atom_feed(root, show_id=show_id, feed_url=validated_feed_url, limit=limit)
    return _parse_rss_feed(root, show_id=show_id, feed_url=validated_feed_url, limit=limit)


def _parse_rss_feed(
    root: ET.Element,
    show_id: str,
    feed_url: str,
    limit: int,
) -> PodcastShowDetailResponse:
    channel = root.find("channel")
    if channel is None:
        raise ValueError("RSS feed is missing required <channel> element.")

    show_title = _child_text(channel, "title") or "Podcast Feed"
    host = _child_text(channel, f"{{{_ITUNES_NS}}}author", "managingEditor", "author")
    description = _child_text(channel, "description", f"{{{_ITUNES_NS}}}summary")

    artwork_url: str | None = None
    itunes_img = channel.find(f"{{{_ITUNES_NS}}}image")
    if itunes_img is not None and itunes_img.attrib.get("href"):
        artwork_url = itunes_img.attrib["href"].strip()
    if not artwork_url:
        img_el = channel.find("image")
        if img_el is not None:
            artwork_url = _child_text(img_el, "url")

    episodes: list[PodcastEpisodeItem] = []
    for item in channel.findall("item"):
        if len(episodes) >= limit:
            break
        enclosure = item.find("enclosure")
        if enclosure is None:
            continue
        raw_audio_url = (enclosure.attrib.get("url") or "").strip()
        mime_type = enclosure.attrib.get("type")
        if not raw_audio_url or not is_audio_enclosure(mime_type, raw_audio_url):
            continue
        try:
            safe_audio_url = validate_public_https_url(raw_audio_url, label="Podcast audio enclosure")
        except InvalidPlaybackHostError:
            continue

        guid = _child_text(item, "guid") or safe_audio_url
        ep_title = _child_text(item, "title") or "Untitled Episode"
        ep_desc = _child_text(item, "description", f"{{{_ITUNES_NS}}}summary")
        pub_date = _child_text(item, "pubDate")
        duration_sec = parse_podcast_duration_seconds(_child_text(item, f"{{{_ITUNES_NS}}}duration"))

        ep_art = artwork_url
        ep_img = item.find(f"{{{_ITUNES_NS}}}image")
        if ep_img is not None and ep_img.attrib.get("href"):
            ep_art = ep_img.attrib["href"].strip()

        ep_id = _stable_feed_id("rss_ep", f"{show_id}:{guid}")
        episodes.append(
            PodcastEpisodeItem(
                id=ep_id,
                source=SourceType.LICENSED_CATALOG,
                source_id=ep_id,
                show_id=show_id,
                show_title=show_title,
                title=ep_title,
                description=ep_desc,
                published_label=pub_date,
                duration_seconds=duration_sec,
                artwork_url=ep_art,
                is_audio_only=True,
                audio_feed_url=safe_audio_url,
            )
        )

    return PodcastShowDetailResponse(
        id=show_id,
        source=SourceType.LICENSED_CATALOG,
        source_id=feed_url,
        title=show_title,
        host=host,
        description=description,
        artwork_url=artwork_url,
        episodes=episodes,
        podcast_isolation_active=True,
    )


def _parse_atom_feed(
    root: ET.Element,
    show_id: str,
    feed_url: str,
    limit: int,
) -> PodcastShowDetailResponse:
    ns = f"{{{_ATOM_NS}}}" if root.tag.startswith("{") else ""
    show_title = _child_text(root, f"{ns}title") or "Podcast Feed"
    description = _child_text(root, f"{ns}subtitle")
    artwork_url = _child_text(root, f"{ns}logo", f"{ns}icon")

    host: str | None = None
    author_el = root.find(f"{ns}author")
    if author_el is not None:
        host = _child_text(author_el, f"{ns}name")

    episodes: list[PodcastEpisodeItem] = []
    for entry in root.findall(f"{ns}entry"):
        if len(episodes) >= limit:
            break
        audio_url: str | None = None
        for link in entry.findall(f"{ns}link"):
            rel = (link.attrib.get("rel") or "").lower()
            href = (link.attrib.get("href") or "").strip()
            mime = link.attrib.get("type")
            if rel == "enclosure" and href and is_audio_enclosure(mime, href):
                try:
                    audio_url = validate_public_https_url(href, label="Atom audio enclosure")
                    break
                except InvalidPlaybackHostError:
                    continue
        if not audio_url:
            continue

        entry_id = _child_text(entry, f"{ns}id") or audio_url
        ep_title = _child_text(entry, f"{ns}title") or "Untitled Episode"
        ep_desc = _child_text(entry, f"{ns}summary", f"{ns}content")
        published = _child_text(entry, f"{ns}published", f"{ns}updated")
        duration_sec = parse_podcast_duration_seconds(_child_text(entry, f"{{{_ITUNES_NS}}}duration"))

        ep_id = _stable_feed_id("atom_ep", f"{show_id}:{entry_id}")
        episodes.append(
            PodcastEpisodeItem(
                id=ep_id,
                source=SourceType.LICENSED_CATALOG,
                source_id=ep_id,
                show_id=show_id,
                show_title=show_title,
                title=ep_title,
                description=ep_desc,
                published_label=published,
                duration_seconds=duration_sec,
                artwork_url=artwork_url,
                is_audio_only=True,
                audio_feed_url=audio_url,
            )
        )

    return PodcastShowDetailResponse(
        id=show_id,
        source=SourceType.LICENSED_CATALOG,
        source_id=feed_url,
        title=show_title,
        host=host,
        description=description,
        artwork_url=artwork_url,
        episodes=episodes,
        podcast_isolation_active=True,
    )


class PodcastFeedService:
    """Fetches and parses publisher-provided RSS/Atom podcast feeds over HTTPS."""

    def __init__(
        self,
        timeout_seconds: float = 8.0,
        http_client: httpx.AsyncClient | None = None,
    ) -> None:
        self._timeout_seconds = timeout_seconds
        self._http_client = http_client

    async def fetch_feed(self, feed_url: str, limit: int = 30) -> PodcastShowDetailResponse:
        validated_url = validate_public_https_url(feed_url, label="Podcast feed URL")
        headers = {
            "Accept": "application/rss+xml, application/atom+xml, application/xml, text/xml;q=0.9",
            "User-Agent": "CadencePodcastClient/0.1.0",
        }
        try:
            if self._http_client is not None:
                resp = await self._http_client.get(
                    validated_url,
                    headers=headers,
                    timeout=self._timeout_seconds,
                    follow_redirects=False,
                )
            else:
                async with httpx.AsyncClient(
                    timeout=self._timeout_seconds,
                    follow_redirects=False,
                ) as client:
                    resp = await client.get(validated_url, headers=headers)
        except httpx.HTTPError as exc:
            safe_msg = redact_sensitive_text(str(exc))
            raise CatalogSourceUnavailable(f"Unable to fetch podcast feed: {safe_msg}") from exc

        if resp.status_code >= 400:
            raise CatalogSourceUnavailable(f"Podcast feed server returned HTTP {resp.status_code}.")
        if len(resp.content) > MAX_FEED_BYTES:
            raise CatalogSourceUnavailable("Podcast feed exceeds maximum allowed size (2 MB).")

        return parse_podcast_feed_xml(resp.text, feed_url=validated_url, limit=limit)
