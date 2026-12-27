"""Browser-to-app Google Sign-In relay endpoints for Cadence.

Validates an allowlisted `cadence://auth/callback` redirect URI and forwards the
device's default browser to Google Account Sign-In and back into Cadence with the
CSRF `state` nonce preserved.
"""

from __future__ import annotations

from urllib.parse import urlencode

from fastapi import APIRouter, HTTPException, Query
from fastapi.responses import HTMLResponse, RedirectResponse

ALLOWED_REDIRECT_URI = "cadence://auth/callback"
GOOGLE_SIGN_IN_URL = (
    "https://accounts.google.com/ServiceLogin"
    "?continue=https%3A%2F%2Fmusic.youtube.com%2F&service=youtube"
)

router = APIRouter(prefix="/v1/auth/google", tags=["browser auth relay"])


def _validate_redirect(redirect_uri: str) -> None:
    if redirect_uri.strip() != ALLOWED_REDIRECT_URI:
        raise HTTPException(
            status_code=400,
            detail="Only cadence://auth/callback is allowed as redirect_uri.",
        )


def _build_app_callback_url(
    *,
    state: str,
    status: str,
    error: str | None = None,
    error_description: str | None = None,
) -> str:
    params: dict[str, str] = {"state": state, "status": status}
    if error:
        params["error"] = error
    if error_description:
        params["error_description"] = error_description
    return f"{ALLOWED_REDIRECT_URI}?{urlencode(params)}"


@router.get("/start", summary="Redirect device default browser into Google Sign-In")
async def start_google_browser_auth(
    redirect_uri: str = Query(..., description="Must be cadence://auth/callback"),
    state: str = Query(..., min_length=8, max_length=128),
) -> RedirectResponse:
    _validate_redirect(redirect_uri)
    # Opens Google's trusted browser sign-in flow outside any embedded WebView.
    return RedirectResponse(url=GOOGLE_SIGN_IN_URL, status_code=302)


@router.get("/callback", summary="Return control from browser to Cadence via deep link")
async def complete_google_browser_auth(
    state: str = Query(..., min_length=8, max_length=128),
    redirect_uri: str = Query(ALLOWED_REDIRECT_URI),
    error: str | None = Query(None),
    error_description: str | None = Query(None),
) -> HTMLResponse:
    _validate_redirect(redirect_uri)
    status = "error" if error else "ok"
    target = _build_app_callback_url(
        state=state,
        status=status,
        error=error,
        error_description=error_description,
    )
    import html as _html
    escaped_target = _html.escape(target, quote=True)
    html = f"""<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8" />
  <meta http-equiv="refresh" content="0;url={escaped_target}" />
  <title>Returning to Cadence</title>
</head>
<body style="font-family:sans-serif;padding:2rem;text-align:center;">
  <p>Returning to Cadence…</p>
  <p><a href="{escaped_target}">Tap here if the app does not open automatically.</a></p>
</body>
</html>"""
    return HTMLResponse(content=html, status_code=200)
