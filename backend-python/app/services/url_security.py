import ipaddress
import re
from urllib.parse import urlparse

_SAFE_ID_REGEX = re.compile(r"^[A-Za-z0-9._:-]{1,160}$")
_SAFE_REQUEST_ID_REGEX = re.compile(r"^[A-Za-z0-9_-]{8,64}$")

_SENSITIVE_KV_PATTERN = re.compile(
    r"(?i)(authorization|cookie|set-cookie|api_key|apikey|api_sig|api_secret|access_token|"
    r"refresh_token|session_key|sk|token|password|secret|sig|signature|auth|"
    r"x-amz-signature|x-amz-credential|x-amz-security-token|x-goog-signature|"
    r"x-goog-api-key|key|key-pair-id|policy|expires)\s*([=:])\s*([^\s,&;\"]+)"
)
_BEARER_PATTERN = re.compile(r"(?i)\bBearer\s+[A-Za-z0-9\-._~+/]+=*")
_GOOGLE_API_KEY_PATTERN = re.compile(r"\bAIza[0-9A-Za-z_-]{20,}\b")


class InvalidIdentifierError(ValueError):
    """Raised when a catalog/source identifier violates safe formatting rules."""


class InvalidPlaybackHostError(ValueError):
    """Raised when a playback URI fails TLS, SSRF, or host allowlist verification."""


def validate_safe_identifier(value: str, field_name: str = "identifier") -> str:
    cleaned = value.strip()
    if not cleaned or ".." in cleaned or not _SAFE_ID_REGEX.fullmatch(cleaned):
        raise InvalidIdentifierError(f"Invalid {field_name}: must match safe identifier characters.")
    return cleaned


def validate_request_id(value: str) -> str:
    cleaned = value.strip()
    if not _SAFE_REQUEST_ID_REGEX.fullmatch(cleaned):
        raise InvalidIdentifierError("Invalid request_id format.")
    return cleaned


def _is_forbidden_hostname(hostname: str) -> bool:
    lowered = hostname.strip().lower().rstrip(".")
    if not lowered:
        return True
    if lowered in {"localhost", "localhost.localdomain"}:
        return True
    if lowered.endswith(".local") or lowered.endswith(".internal") or lowered.endswith(".localhost"):
        return True
    try:
        ip = ipaddress.ip_address(lowered)
        # Reject all raw IP literals (loopback, private, link-local, metadata, multicast, reserved)
        if (
            ip.is_private
            or ip.is_loopback
            or ip.is_link_local
            or ip.is_multicast
            or ip.is_reserved
            or ip.is_unspecified
            or True
        ):
            return True
    except ValueError:
        pass
    return False


def _host_matches_allowlist(hostname: str, allowed_hosts: frozenset[str] | set[str]) -> bool:
    lowered = hostname.strip().lower().rstrip(".")
    if not lowered or not allowed_hosts:
        return False
    for entry in allowed_hosts:
        candidate = entry.strip().lower().rstrip(".")
        if not candidate:
            continue
        if lowered == candidate or lowered.endswith(f".{candidate}"):
            return True
    return False


def validate_public_https_url(uri: str, label: str = "URL") -> str:
    """Validates a public HTTPS URL (e.g., publisher RSS/Atom podcast feed or audio enclosure)
    against scheme downgrade, embedded credentials, non-standard ports, and SSRF targets."""
    trimmed = uri.strip()
    if not trimmed:
        raise InvalidPlaybackHostError(f"{label} cannot be empty.")

    parsed = urlparse(trimmed)
    scheme = (parsed.scheme or "").lower()
    if scheme != "https":
        raise InvalidPlaybackHostError(f"{label} scheme '{scheme or 'missing'}' is not permitted; HTTPS is required.")

    if parsed.username or parsed.password:
        raise InvalidPlaybackHostError(f"{label} must not contain embedded credentials.")

    if parsed.port not in (None, 443):
        raise InvalidPlaybackHostError(f"{label} port {parsed.port} is not permitted.")

    hostname = (parsed.hostname or "").strip().lower()
    if _is_forbidden_hostname(hostname):
        raise InvalidPlaybackHostError(f"{label} host is loopback, private, IP-literal, or disallowed.")

    return trimmed


def validate_authorized_tls_uri(
    uri: str,
    allowed_hosts: frozenset[str] | set[str],
    allow_http_for_local_dev: bool = False,
) -> str:
    trimmed = uri.strip()
    if not trimmed:
        raise InvalidPlaybackHostError("Playback URI cannot be empty.")

    parsed = urlparse(trimmed)
    scheme = (parsed.scheme or "").lower()
    if scheme != "https" and not (allow_http_for_local_dev and scheme == "http"):
        raise InvalidPlaybackHostError(f"Playback URI scheme '{scheme or 'missing'}' is not permitted; HTTPS is required.")

    if parsed.username or parsed.password:
        raise InvalidPlaybackHostError("Playback URI must not contain embedded credentials.")

    if parsed.port not in (None, 443):
        raise InvalidPlaybackHostError(f"Playback URI port {parsed.port} is not permitted.")

    hostname = (parsed.hostname or "").strip().lower()
    if _is_forbidden_hostname(hostname):
        raise InvalidPlaybackHostError("Playback host is loopback, private, IP-literal, or disallowed.")

    if not _host_matches_allowlist(hostname, allowed_hosts):
        raise InvalidPlaybackHostError(f"Playback host '{hostname}' is not in the authorized provider allowlist.")

    return trimmed


def redact_sensitive_text(raw: str) -> str:
    sanitized = _BEARER_PATTERN.sub("Bearer [REDACTED]", raw)
    sanitized = _GOOGLE_API_KEY_PATTERN.sub("[REDACTED_API_KEY]", sanitized)
    sanitized = _SENSITIVE_KV_PATTERN.sub(r"\1\2[REDACTED]", sanitized)
    return sanitized
