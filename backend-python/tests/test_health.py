from fastapi.testclient import TestClient

from app.main import create_app


def test_health_endpoint_returns_ok() -> None:
    app = create_app()
    with TestClient(app) as client:
        response = client.get("/health")
        v1_response = client.get("/v1/health")
    assert response.status_code == 200
    assert v1_response.status_code == 200
    payload = v1_response.json()
    assert payload["status"] == "ok"
    assert payload["service"] == "cadence-backend"
    assert payload["contract_version"] == "1.0.0"
    assert payload["music_filter_active"] is True
    assert payload["data_api"] is not None
    assert "quota_estimate" in payload["data_api"]
    assert "enabled" in payload["data_api"]
    assert "last_error" in payload["data_api"]


def test_openapi_exposes_core_routes() -> None:
    app = create_app()
    schema = app.openapi()
    paths = schema.get("paths", {})
    assert "/health" in paths
    assert "/v1/health" in paths
    assert "/search" in paths
    assert "/catalog/quick-picks" in paths
    assert "/catalog/tracks/{track_id}" in paths
    assert "/catalog/albums/{album_id}" in paths
    assert "/catalog/artists/{artist_id}" in paths
    assert "/catalog/radio/{track_id}" in paths
    assert "/playlists/{playlist_id}" in paths
    assert "/stream/{track_id}" in paths

