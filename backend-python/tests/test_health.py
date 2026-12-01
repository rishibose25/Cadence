from fastapi.testclient import TestClient

from app.main import create_app


def test_health_endpoint_returns_ok() -> None:
    app = create_app()
    with TestClient(app) as client:
        response = client.get("/health")
    assert response.status_code == 200
    payload = response.json()
    assert payload["status"] == "ok"
    assert payload["service"] == "cadence-backend"
    assert payload["contract_version"] == "1.0.0"
    assert payload["music_filter_active"] is True


def test_openapi_exposes_core_routes() -> None:
    app = create_app()
    schema = app.openapi()
    paths = schema.get("paths", {})
    assert "/health" in paths
    assert "/search" in paths
    assert "/catalog/quick-picks" in paths
    assert "/catalog/tracks/{track_id}" in paths
    assert "/catalog/albums/{album_id}" in paths
    assert "/catalog/artists/{artist_id}" in paths
    assert "/catalog/radio/{track_id}" in paths
    assert "/playlists/{playlist_id}" in paths
    assert "/stream/{track_id}" in paths

