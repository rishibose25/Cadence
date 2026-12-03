from urllib.parse import parse_qsl, urlencode, urlsplit, urlunsplit

LOSSLESS_CODECS = {"flac", "alac", "wav", "aiff", "pcm"}
_SENSITIVE_QUERY_KEYS = {"sig", "signature", "lsig", "s", "n", "ip", "ipbits", "pot", "token", "auth", "key"}


def parse_accept_codecs(raw: str | None) -> list[str]:
    if not raw:
        return []
    seen: list[str] = []
    for part in raw.split(","):
        cleaned = part.strip().lower()
        if cleaned and cleaned not in seen:
            seen.append(cleaned)
    return seen


def normalize_codec_name(mime_type: str | None, explicit_codec: str | None = None) -> str | None:
    if explicit_codec:
        c = explicit_codec.strip().lower()
        if c:
            return c
    if not mime_type:
        return None
    lower = mime_type.lower()
    if "opus" in lower:
        return "opus"
    if "mp4a.40.5" in lower or "mp4a.40.29" in lower or "he-aac" in lower:
        return "he-aac"
    if "mp4a" in lower or "aac" in lower:
        return "aac"
    if "vorbis" in lower:
        return "vorbis"
    if "flac" in lower:
        return "flac"
    if "alac" in lower:
        return "alac"
    if "mp3" in lower or "mpeg" in lower:
        return "mp3"
    return None


def is_codec_accepted(codec: str | None, accepted: list[str]) -> bool:
    if not accepted:
        return True
    if not codec:
        return False
    norm = codec.strip().lower()
    if norm in accepted:
        return True
    if norm in {"he-aac", "aac-lc"} and "aac" in accepted:
        return True
    return False


def select_transcode_target(
    source_codec: str | None,
    accepted: list[str],
) -> str | None:
    """Chooses a safe transcode target only when no compatible native codec exists.

    Never transcodes lossy->lossy when a compatible native format exists.
    Lossless sources target FLAC (or ALAC/WAV if FLAC is unsupported);
    lossy sources target Opus when supported, otherwise AAC.
    """
    if is_codec_accepted(source_codec, accepted):
        return None

    is_lossless = (source_codec or "").strip().lower() in LOSSLESS_CODECS
    if is_lossless:
        for candidate in ("flac", "alac", "wav"):
            if not accepted or candidate in accepted:
                return candidate
        return "flac"

    if not accepted or "opus" in accepted:
        return "opus"
    if "aac" in accepted:
        return "aac"
    return accepted[0]


def build_ffmpeg_transcode_args(
    input_uri: str,
    target_codec: str,
    bitrate_kbps: int = 160,
) -> list[str]:
    codec_lower = target_codec.strip().lower()
    base = [
        "ffmpeg",
        "-hide_banner",
        "-loglevel",
        "error",
        "-i",
        input_uri,
        "-vn",
        "-map",
        "0:a:0",
    ]
    if codec_lower == "flac":
        return [*base, "-c:a", "flac", "-f", "flac", "pipe:1"]
    if codec_lower == "aac":
        return [*base, "-c:a", "aac", "-b:a", f"{max(64, bitrate_kbps)}k", "-f", "adts", "pipe:1"]
    return [*base, "-c:a", "libopus", "-b:a", f"{max(48, bitrate_kbps)}k", "-f", "ogg", "pipe:1"]


def redact_stream_url(raw_url: str | None) -> str | None:
    if not raw_url:
        return raw_url
    parts = urlsplit(raw_url)
    if not parts.query:
        return raw_url
    cleaned = [
        (k, "[REDACTED]" if k.lower() in _SENSITIVE_QUERY_KEYS and v else v)
        for k, v in parse_qsl(parts.query, keep_blank_values=True)
    ]
    return urlunsplit((parts.scheme, parts.netloc, parts.path, urlencode(cleaned), parts.fragment))
