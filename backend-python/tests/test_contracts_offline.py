"""Offline unittest suite verifying committed JSON schema contracts without third-party packages."""

import json
from pathlib import Path
import unittest


class TestCommittedContractSchemasOffline(unittest.TestCase):
    def setUp(self) -> None:
        self.contracts_dir = Path(__file__).resolve().parents[2] / "contracts"

    def test_all_contract_json_schemas_parse_and_align(self) -> None:
        track = json.loads((self.contracts_dir / "track.schema.json").read_text())
        self.assertEqual(track["title"], "Track")
        for key in ("id", "source", "source_id", "title"):
            self.assertIn(key, track["required"])

        resolution = json.loads((self.contracts_dir / "playback_resolution.schema.json").read_text())
        self.assertEqual(resolution["title"], "PlaybackResolution")
        for key in ("request_id", "track_id", "source", "source_id", "status"):
            self.assertIn(key, resolution["required"])
        self.assertEqual(
            resolution["$defs"]["PlaybackStatus"]["enum"],
            [
                "ready",
                "not_authorized",
                "unavailable",
                "unsupported_source",
                "expired",
                "network_failure",
            ],
        )

        refresh = json.loads((self.contracts_dir / "playback_refresh_request.schema.json").read_text())
        self.assertEqual(refresh["title"], "PlaybackRefreshRequest")
        self.assertEqual(set(refresh["required"]), {"source_id", "track_id", "request_id"})
        self.assertIn("accept_codecs", refresh["properties"])
        self.assertIn("preferred_codec", refresh["properties"])

        search_req = json.loads((self.contracts_dir / "catalog_search_request.schema.json").read_text())
        self.assertEqual(search_req["title"], "CatalogSearchRequest")
        self.assertEqual(search_req["required"], ["query"])
        self.assertIn("include_music_videos", search_req["properties"])


if __name__ == "__main__":
    unittest.main()
