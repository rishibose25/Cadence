import json
from pathlib import Path

from app.main import create_app
from app.schemas.track import (
    CatalogSearchRequest,
    HealthResponse,
    PlaybackRefreshRequest,
    PlaybackResolution,
    Track,
)


def test_track_schema_matches_committed_contract() -> None:
    repo_root = Path(__file__).resolve().parents[2]
    committed = json.loads((repo_root / "contracts" / "track.schema.json").read_text())
    generated = Track.model_json_schema()
    assert generated["properties"].keys() == committed["properties"].keys()
    assert set(generated.get("required", [])) == set(committed.get("required", []))


def test_health_schema_matches_committed_contract() -> None:
    repo_root = Path(__file__).resolve().parents[2]
    committed = json.loads((repo_root / "contracts" / "health.schema.json").read_text())
    generated = HealthResponse.model_json_schema()
    assert generated["properties"].keys() == committed["properties"].keys()
    assert set(generated.get("required", [])) == set(committed.get("required", []))


def test_playback_resolution_and_v1_request_schemas_match_committed_contracts() -> None:
    repo_root = Path(__file__).resolve().parents[2]
    committed = json.loads(
        (repo_root / "contracts" / "playback_resolution.schema.json").read_text()
    )
    generated = PlaybackResolution.model_json_schema()
    assert generated["properties"].keys() == committed["properties"].keys()
    assert set(generated.get("required", [])) == set(committed.get("required", []))

    committed_refresh = json.loads(
        (repo_root / "contracts" / "playback_refresh_request.schema.json").read_text()
    )
    generated_refresh = PlaybackRefreshRequest.model_json_schema()
    assert generated_refresh["properties"].keys() == committed_refresh["properties"].keys()
    assert set(generated_refresh.get("required", [])) == set(committed_refresh.get("required", []))

    committed_search = json.loads(
        (repo_root / "contracts" / "catalog_search_request.schema.json").read_text()
    )
    generated_search = CatalogSearchRequest.model_json_schema()
    assert generated_search["properties"].keys() == committed_search["properties"].keys()
    assert set(generated_search.get("required", [])) == set(committed_search.get("required", []))

    paths = create_app().openapi().get("paths", {})
    assert "/v1/catalog/search" in paths
    assert "/v1/playback/resolve" in paths
    assert "/v1/playback/refresh" in paths

    openapi_path = repo_root / "contracts" / "openapi.json"
    if openapi_path.exists():
        openapi = json.loads(openapi_path.read_text())
        assert "/playback/resolve" in openapi.get("paths", {})
        assert "/v1/playback/resolve" in openapi.get("paths", {})
        assert "/v1/playback/refresh" in openapi.get("paths", {})
        assert "/v1/catalog/search" in openapi.get("paths", {})
