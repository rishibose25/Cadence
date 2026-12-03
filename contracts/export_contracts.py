#!/usr/bin/env python3
"""Export Track, HealthResponse, and OpenAPI schemas from FastAPI into contracts/."""

import json
import sys
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[1]
BACKEND_DIR = REPO_ROOT / "backend-python"
CONTRACTS_DIR = REPO_ROOT / "contracts"
sys.path.insert(0, str(BACKEND_DIR))

from app.main import create_app  # noqa: E402
from app.schemas.track import HealthResponse, PlaybackResolution, Track  # noqa: E402


def main() -> None:
    CONTRACTS_DIR.mkdir(parents=True, exist_ok=True)
    (CONTRACTS_DIR / "track.schema.json").write_text(
        json.dumps(Track.model_json_schema(), indent=2) + "\n"
    )
    (CONTRACTS_DIR / "health.schema.json").write_text(
        json.dumps(HealthResponse.model_json_schema(), indent=2) + "\n"
    )
    (CONTRACTS_DIR / "playback_resolution.schema.json").write_text(
        json.dumps(PlaybackResolution.model_json_schema(), indent=2) + "\n"
    )
    app = create_app()
    (CONTRACTS_DIR / "openapi.json").write_text(
        json.dumps(app.openapi(), indent=2) + "\n"
    )
    print(
        "Exported contracts/track.schema.json, health.schema.json, "
        "playback_resolution.schema.json, and openapi.json"
    )


if __name__ == "__main__":
    main()
