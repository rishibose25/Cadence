"""Integration test for search validation -> worker -> mapping flow (E2)."""

import pytest
from unittest.mock import AsyncMock, patch, MagicMock

from app.config import Settings
from app.services.ytdlp.worker import YtdlpWorkerPool
from app.services.ytdlp.search import YtdlpSearchService
from app.services.ytdlp.validation import ValidatedSearchQuery, SearchKind, SearchSort
from app.schemas.ytdlp import SearchResponse


class TestSearchServiceIntegration:
    @pytest.fixture
    def settings(self):
        return Settings(
            ytdlp_enabled=True,
            ytdlp_workers=1,
            ytdlp_request_timeout_s=5.0,
            ytdlp_socket_timeout_s=10.0,
        )

    @pytest.fixture
    async def worker_pool(self, settings):
        pool = YtdlpWorkerPool(settings)
        await pool.start()
        yield pool
        await pool.stop()

    @pytest.fixture
    def search_service(self, settings, worker_pool):
        return YtdlpSearchService(settings=settings, worker_pool=worker_pool)

    async def test_search_flow_validates_then_maps(self, search_service, worker_pool):
        """Full flow: validate -> worker -> mapping -> SearchResponse."""
        # Mock the worker's run_search to return fixture data
        import json
        with open("tests/fixtures/ytdlp/search_result.json") as f:
            fixture_data = json.load(f)

        worker_pool.run_search = AsyncMock(return_value=fixture_data)

        response = await search_service.search(
            query="radiohead creep",
            kind="all",
            limit=20,
            sort="relevance",
            request_id="test_req_123",
        )

        assert isinstance(response, SearchResponse)
        assert response.query == "radiohead creep"
        assert response.kind == "all"
        assert response.sort == "relevance"
        assert len(response.items) == 2
        assert response.resolver_version != "unknown"
        assert response.cached is False

        # Verify item mapping
        track = response.items[0]
        assert track.video_id == "YE7VzlLtp-4"
        assert track.result_type == "track"
        assert track.title == "Radiohead - Creep"
        assert track.channel_or_author == "Radiohead"
        assert track.duration_s == 233
        assert track.kind == "music"

        playlist = response.items[1]
        assert playlist.playlist_id == "PLxO4C9zQ2kX7Zq9qz8b0qCwYrJkLmN1oP"
        assert playlist.result_type == "playlist"

    async def test_search_rejects_invalid_query(self, search_service):
        with pytest.raises(Exception) as exc_info:
            await search_service.search(
                query="",  # empty after sanitization
                kind="all",
                limit=20,
                sort="relevance",
                request_id="test_req",
            )
        # Should raise HTTPException with 400
        assert exc_info.value.status_code == 400

    async def test_search_rejects_invalid_limit(self, search_service):
        with pytest.raises(Exception) as exc_info:
            await search_service.search(
                query="test",
                kind="all",
                limit=100,  # > max 50
                sort="relevance",
                request_id="test_req",
            )
        assert exc_info.value.status_code == 400

    async def test_search_rejects_invalid_sort(self, search_service):
        with pytest.raises(Exception) as exc_info:
            await search_service.search(
                query="test",
                kind="all",
                limit=20,
                sort="invalid",
                request_id="test_req",
            )
        assert exc_info.value.status_code == 400

    async def test_search_sanitizes_query(self, search_service, worker_pool):
        """Control chars and whitespace should be stripped."""
        import json
        with open("tests/fixtures/ytdlp/search_result.json") as f:
            fixture_data = json.load(f)

        worker_pool.run_search = AsyncMock(return_value=fixture_data)

        response = await search_service.search(
            query="  radio\x00head\tcreep\n  ",
            kind="all",
            limit=20,
            sort="relevance",
            request_id="test_req",
        )

        assert response.query == "radiohead creep"

    async def test_search_kind_music_infers_track(self, search_service, worker_pool):
        """Music kind should infer track kind for videos."""
        import json
        with open("tests/fixtures/ytdlp/search_result.json") as f:
            fixture_data = json.load(f)

        worker_pool.run_search = AsyncMock(return_value=fixture_data)

        response = await search_service.search(
            query="radiohead",
            kind="music",
            limit=20,
            sort="relevance",
            request_id="test_req",
        )

        # Video entries should have kind="music"
        for item in response.items:
            if item.video_id:
                assert item.kind == "music"