import json
from pathlib import Path

from app.schemas.track import HealthResponse, Track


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
