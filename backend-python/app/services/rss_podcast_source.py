"""Publisher RSS 2.0 / Atom podcast feed parser and safe enclosure resolver.

Strictly distinguishes publisher-supplied podcast audio enclosures from
YouTube-hosted video metadata: never treats a YouTube video ID or YouTube URL
as a podcast enclosure audio stream.
"""

from __future__ import annotations

import hashlib
import re
import xml.etree.ElementTree as ET
from dataclasses import dataclass
from urllib.parse import urlparse

from app.services.url_security import (
    InvalidPlaybackHostError,
    is_youtube_watch_or_media_host,
    validate_https_enclosure_uri,
)

_ITUNES_NS = "{http://www.itunes.com/dtds/podcast-1.0.dtd}"
_ATOM_NS = "{http://www.w3.org/2005/Atom}"

_PERMITTED_AUDIO_EXTENSIONS = (".mp3", ".m4a", ".aac", ".ogg", ".opus", ".flac", ".wav")


@dataclass(frozen=True)
class ParsedPodcastEpisode:
    id: str
    source_id: str
    show_id: str
    show_title: str
    title: str
    description: str | None
    published_label: str | None
    duration_seconds: int | None
    artwork_url: str | None
    enclosure_url: str
    enclosure_mime_type: str | None
    feed_url: str


@dataclass(frozen=True)
class ParsedPodcastFeed:
    show_id: str
    source_id: str
    title: str
    host: str | None
    description: str | None
    artwork_url: str | None
    feed_url: str
    episodes: list[ParsedPodcastEpisode]


def _parse_itunes_duration(raw: str | None) -> int | None:
    if not raw:
        return None
    cleaned = raw.strip()
    if not cleaned:
        return None
    if cleaned.isdigit():
        return max(0, int(cleaned))
    parts = cleaned.split(":")
    if len(parts) == 2 and all(p.isdigit() for p in parts):
        return int(parts[0]) * 60 + int(parts[1])
    if len(parts) == 3 and all(p.isdigit() for p in parts):
        return int(parts[0]) * 3600 + int(parts[1]) * 60 + int(parts[2])
    return None


def _is_permitted_enclosure_mime(mime_type: str | None, url: str) -> bool:
    if mime_type:
        lowered = mime_type.split(";")[0].strip().lower()
        if lowered.startswith("audio/"):
            return True
        if lowered.startswith("video/"):
            return False
    path = (urlparse(url).path or "").lower()
    return path.endswith(_PERMITTED_AUDIO_EXTENSIONS)


def _stable_id(prefix: str, value: str) -> str:
    digest = hashlib.sha256(value.encode("utf-8")).hexdigest()[:16]
    return f"{prefix}_{digest}"


def is_youtube_podcast_identifier(source_or_track_id: str) -> bool:
    """Return True if an identifier points to YouTube metadata rather than RSS audio."""
    trimmed = source_or_track_id.strip()
    if trimmed.startswith(("ytm:", "yt:", "youtube:")):
        return True
    parsed = urlparse(trimmed)
    if parsed.scheme in {"http", "https"} and parsed.hostname:
        return is_youtube_watch_or_media_host(parsed.hostname)
    # Bare 11-char YouTube video ID heuristic rejected unless explicit enclosure URI is provided
    if re.fullmatch(r"[A-Za-z0-9_-]{11}", trimmed):
        return True
    return False


def parse_podcast_feed_xml(
    xml_text: str,
    feed_url: str,
    *,
    allowed_enclosure_hosts: frozenset[str] | set[str] | None = None,
    allow_http_for_local_dev: bool = False,
) -> ParsedPodcastFeed:
    """Parse an RSS 2.0 or Atom XML feed containing verified audio enclosures.

    Items lacking a valid HTTPS audio enclosure or pointing at YouTube domains
    are excluded.
    """
    validated_feed_url = validate_https_enclosure_uri(
        feed_url,
        allowed_hosts=None,
        allow_http_for_local_dev=allow_http_for_local_dev,
    )
    root = ET.fromstring(xml_text)

    channel = root.find("channel")
    if channel is not None:
        return _parse_rss_channel(
            channel=channel,
            feed_url=validated_feed_url,
            allowed_enclosure_hosts=allowed_enclosure_hosts,
            allow_http_for_local_dev=allow_http_for_local_dev,
        )

    if root.tag == f"{_ATOM_NS}feed" or root.tag == "feed":
        return _parse_atom_feed(
            feed=root,
            feed_url=validated_feed_url,
            allowed_enclosure_hosts=allowed_enclosure_hosts,
            allow_http_for_local_dev=allow_http_for_local_dev,
        )

    raise ValueError("Unsupported podcast feed XML root element; expected RSS <channel> or Atom <feed>.")


def _parse_rss_channel(
    channel: ET.Element,
    feed_url: str,
    *,
    allowed_enclosure_hosts: frozenset[str] | set[str] | None,
    allow_http_for_local_dev: bool,
) -> ParsedPodcastFeed:
    show_title = (channel.findtext("title") or "").strip() or "Podcast Show"
    description = (channel.findtext("description") or channel.findtext(f"{_ITUNES_NS}summary") or "").strip() or None
    host = (channel.findtext(f"{_ITUNES_NS}author") or channel.findtext("managingEditor") or "").strip() or None

    artwork_url: str | None = None
    itunes_img = channel.find(f"{_ITUNES_NS}image")
    if itunes_img is not None and itunes_img.attrib.get("href"):
        artwork_url = itunes_img.attrib["href"].strip()
    else:
        artwork_url = (channel.findtext("image/url") or "").strip() or None

    show_source_id = _stable_id("rss_show", feed_url)
    show_id = f"rss:{show_source_id}"

    episodes: list[ParsedPodcastEpisode] = []
    for item in channel.findall("item"):
        enclosure = item.find("enclosure")
        if enclosure is None:
            continue
        raw_url = (enclosure.attrib.get("url") or "").strip()
        mime_type = (enclosure.attrib.get("type") or "").strip() or None
        if not raw_url or not _is_permitted_enclosure_mime(mime_type, raw_url):
            continue
        try:
            safe_enclosure = validate_https_enclosure_uri(
                raw_url,
                allowed_hosts=allowed_enclosure_hosts,
                allow_http_for_local_dev=allow_http_for_local_dev,
            )
        except InvalidPlaybackHostError:
            continue

        title = (item.findtext("title") or "").strip()
        if not title:
            continue
        guid = (item.findtext("guid") or safe_enclosure).strip()
        ep_source_id = _stable_id("rss_ep", f"{feed_url}|{guid}")
        ep_desc = (item.findtext("description") or item.findtext(f"{_ITUNES_NS}summary") or "").strip() or None
        pub_date = (item.findtext("pubDate") or "").strip() or None
        duration = _parse_itunes_duration(item.findtext(f"{_ITUNES_NS}duration"))

        ep_img_el = item.find(f"{_ITUNES_NS}image")
        ep_artwork = (
            ep_img_el.attrib.get("href", "").strip()
            if ep_img_el is not None and ep_img_el.attrib.get("href")
            else artwork_url
        )

        episodes.append(
            ParsedPodcastEpisode(
                id=f"rss:{ep_source_id}",
                source_id=ep_source_id,
                show_id=show_id,
                show_title=show_title,
                title=title,
                description=ep_desc,
                published_label=pub_date,
                duration_seconds=duration,
                artwork_url=ep_artwork,
                enclosure_url=safe_enclosure,
                enclosure_mime_type=mime_type,
                feed_url=feed_url,
            )
        )

    return ParsedPodcastFeed(
        show_id=show_id,
        source_id=show_source_id,
        title=show_title,
        host=host,
        description=description,
        artwork_url=artwork_url,
        feed_url=feed_url,
        episodes=episodes,
    )


def _parse_atom_feed(
    feed: ET.Element,
    feed_url: str,
    *,
    allowed_enclosure_hosts: frozenset[str] | set[str] | None,
    allow_http_for_local_dev: bool,
) -> ParsedPodcastFeed:
    ns = _ATOM_NS if feed.tag.startswith("{") else ""
    show_title = (feed.findtext(f"{ns}title") or "").strip() or "Podcast Show"
    description = (feed.findtext(f"{ns}subtitle") or "").strip() or None
    host = (feed.findtext(f"{ns}author/{ns}name") or "").strip() or None
    artwork_url = (feed.findtext(f"{ns}logo") or feed.findtext(f"{ns}icon") or "").strip() or None

    show_source_id = _stable_id("rss_show", feed_url)
    show_id = f"rss:{show_source_id}"

    episodes: list[ParsedPodcastEpisode] = []
    for entry in feed.findall(f"{ns}entry"):
        enclosure_link = None
        for link in entry.findall(f"{ns}link"):
            if (link.attrib.get("rel") or "").strip().lower() == "enclosure":
                enclosure_link = link
                break
        if enclosure_link is None:
            continue

        raw_url = (enclosure_link.attrib.get("href") or "").strip()
        mime_type = (enclosure_link.attrib.get("type") or "").strip() or None
        if not raw_url or not _is_permitted_enclosure_mime(mime_type, raw_url):
            continue
        try:
            safe_enclosure = validate_https_enclosure_uri(
                raw_url,
                allowed_hosts=allowed_enclosure_hosts,
                allow_http_for_local_dev=allow_http_for_local_dev,
            )
        except InvalidPlaybackHostError:
            continue

        title = (entry.findtext(f"{ns}title") or "").strip()
        if not title:
            continue
        guid = (entry.findtext(f"{ns}id") or safe_enclosure).strip()
        ep_source_id = _stable_id("rss_ep", f"{feed_url}|{guid}")
        ep_desc = (entry.findtext(f"{ns}summary") or entry.findtext(f"{ns}content") or "").strip() or None
        published = (entry.findtext(f"{ns}published") or entry.findtext(f"{ns}updated") or "").strip() or None

        episodes.append(
            ParsedPodcastEpisode(
                id=f"rss:{ep_source_id}",
                source_id=ep_source_id,
                show_id=show_id,
                show_title=show_title,
                title=title,
                description=ep_desc,
                published_label=published,
                duration_seconds=None,
                artwork_url=artwork_url,
                enclosure_url=safe_enclosure,
                enclosure_mime_type=mime_type,
                feed_url=feed_url,
            )
        )

    return ParsedPodcastFeed(
        show_id=show_id,
        source_id=show_source_id,
        title=show_title,
        host=host,
        description=description,
        artwork_url=artwork_url,
        feed_url=feed_url,
        episodes=episodes,
    )
