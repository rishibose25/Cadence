"""Tests for yt-dlp podcast episodes endpoint (E4)."""

import pytest
from unittest.mock import AsyncMock, MagicMock, patch

from app.config import Settings
from app.services.ytdlp.worker import YtdlpWorkerPool
from app.routers.yt_podcasts import get_podcast_episodes
from app.services.ytdlp.validation import ValidatedPlaylistId
from app.schemas.ytdlp import EpisodeListResponse, EpisodeItem
from app.services.ytdlp.errors import map_ytdlp_exception, TypedYtdlpError


@pytest.fixture
def settings():
    return Settings(
        ytdlp_enabled=True,
        ytdlp_workers=1,
        ytdlp_request_timeout_s=5.0,
        ytdlp_socket_timeout_s=10.0,
    )


@pytest.fixture
def mock_worker_pool():
    pool = MagicMock(spec=YtdlpWorkerPool)
    pool.run_episodes = AsyncMock()
    return pool


class TestPodcastEpisodesEndpoint:
    @pytest.mark.asyncio
    async def test_valid_playlist_returns_episodes(self, settings, mock_worker_pool):
        """Valid playlist ID returns mapped episodes."""
        # Mock worker response
        mock_worker_pool.run_episodes.return_value = {
            "id": "PLxO4C9zQ2kX7Zq9qz8b0qCwYrJkLmN1oP",
            "title": "Test Podcast Show",
            "entries": [
                {
                    "_type": "url",
                    "id": "EP1VID12345",
                    "title": "Episode 1: Introduction",
                    "duration": 3600,
                    "timestamp": 1700000000,
                    "channel": "Podcast Host",
                },
                {
                    "_type": "url",
                    "id": "EP2VID12345",
                    "title": "Episode 2: Deep Dive",
                    "duration": 4200,
                    "upload_date": "20231115",
                    "uploader": "Podcast Host",
                },
            ],
        }

        response = await get_podcast_episodes(
            id="PLxO4C9zQ2kX7Zq9qz8b0qCwYrJkLmN1oP",
            limit=50,
            x_request_id="test_req",
            worker_pool=mock_worker_pool,
            settings=settings,
        )

        assert isinstance(response, EpisodeListResponse)
        assert response.playlist_id == "PLxO4C9zQ2kX7Zq9qz8b0qCwYrJkLmN1oP"
        assert response.title == "Test Podcast Show"
        assert len(response.episodes) == 2
        assert response.episodes[0].video_id == "EP1VID12345"
        assert response.episodes[0].title == "Episode 1: Introduction"
        assert response.episodes[0].duration_s == 3600
        assert response.episodes[0].published_at is not None
        assert response.episodes[0].channel_or_author == "Podcast Host"

    @pytest.mark.asyncio
    async def test_invalid_playlist_id_rejected(self, settings, mock_worker_pool):
        """Invalid playlist ID format returns 400."""
        with pytest.raises(Exception) as exc_info:
            await get_podcast_episodes(
                id="invalid",  # Too short, doesn't match regex
                limit=50,
                x_request_id="test_req",
                worker_pool=mock_worker_pool,
                settings=settings,
            )

        assert exc_info.value.status_code == 400

    @pytest.mark.asyncio
    async def test_limit_applied(self, settings, mock_worker_pool):
        """Limit parameter caps returned episodes."""
        mock_worker_pool.run_episodes.return_value = {
            "id": "PLTEST12345678",
            "title": "Test",
            "entries": [
                {"_type": "url", "id": f"EP{i}VID12345", "title": f"Episode {i}", "duration": 3600}
                for i in range(10)
            ],
        }

        response = await get_podcast_episodes(
            id="PLTEST12345678",
            limit=3,
            x_request_id="test_req",
            worker_pool=mock_worker_pool,
            settings=settings,
        )

        assert len(response.episodes) == 3

    @pytest.mark.asyncio
    async def test_empty_entries_returns_empty_list(self, settings, mock_worker_pool):
        """Playlist with no entries returns empty list."""
        mock_worker_pool.run_episodes.return_value = {
            "id": "PLTEST12345678",
            "title": "Empty Show",
            "entries": [],
        }

        response = await get_podcast_episodes(
            id="PLTEST12345678",
            limit=50,
            x_request_id="test_req",
            worker_pool=mock_worker_pool,
            settings=settings,
        )

        assert len(response.episodes) == 0

    @pytest.mark.asyncio
    async def test_invalid_entries_dropped(self, settings, mock_worker_pool):
        """Entries with invalid video_id are dropped silently."""
        mock_worker_pool.run_episodes.return_value = {
            "id": "PLTEST12345678",
            "title": "Test",
            "entries": [
                {"_type": "url", "id": "not_valid", "title": "Bad"},
                {"_type": "url", "id": "GOODVID1234", "title": "Good", "duration": 3600},  # 11 chars
            ],
        }

        response = await get_podcast_episodes(
            id="PLTEST12345678",
            limit=50,
            x_request_id="test_req",
            worker_pool=mock_worker_pool,
            settings=settings,
        )

        assert len(response.episodes) == 1
        assert response.episodes[0].video_id == "GOODVID1234"

    @pytest.mark.asyncio
    async def test_timeout_mapped_to_error(self, settings, mock_worker_pool):
        """Worker timeout mapped to typed error."""
        import asyncio
        mock_worker_pool.run_episodes.side_effect = asyncio.TimeoutError()

        with pytest.raises(Exception) as exc_info:
            await get_podcast_episodes(
                id="PLTEST12345678",
                limit=50,
                x_request_id="test_req",
                worker_pool=mock_worker_pool,
                settings=settings,
            )

        assert exc_info.value.status_code == 504


class TestMapEpisodes:
    """Test the mapping function directly."""

    def test_maps_flat_playlist_to_episodes(self):
        from app.services.ytdlp.mapping import map_episodes

        playlist_info = {
            "id": "PLxO4C9zQ2kX7Zq9qz8b0qCwYrJkLmN1oP",
            "title": "Podcast Show Title",
            "entries": [
                {
                    "_type": "url",
                    "id": "EP1VID12345",
                    "title": "Episode 1: Introduction",
                    "duration": 3600,
                    "timestamp": 1700000000,
                    "channel": "Podcast Host",
                },
                {
                    "_type": "url",
                    "id": "EP2VID12345",
                    "title": "Episode 2: Deep Dive",
                    "duration": 4200,
                    "upload_date": "20231115",
                    "uploader": "Podcast Host",
                },
            ],
        }

        playlist_title, episodes = map_episodes(playlist_info, "PLxO4C9zQ2kX7Zq9qz8b0qCwYrJkLmN1oP")

        assert playlist_title == "Podcast Show Title"
        assert len(episodes) == 2
        assert episodes[0].video_id == "EP1VID12345"
        assert episodes[0].title == "Episode 1: Introduction"
        assert episodes[0].duration_s == 3600
        assert episodes[0].published_at is not None
        assert episodes[0].channel_or_author == "Podcast Host"

    def test_handles_missing_optional_fields(self):
        from app.services.ytdlp.mapping import map_episodes

        playlist_info = {
            "id": "PLTEST12345678",
            "title": "Test",
            "entries": [
                {"_type": "url", "id": "EP1VID12345", "title": "Minimal Episode"},
            ],
        }

        _, episodes = map_episodes(playlist_info, "PLTEST12345678")

        assert len(episodes) == 1
        assert episodes[0].video_id == "EP1VID12345"
        assert episodes[0].title == "Minimal Episode"
        assert episodes[0].duration_s is None
        assert episodes[0].published_at is None
        assert episodes[0].channel_or_author is None

    def test_drops_non_video_entries(self):
        from app.services.ytdlp.mapping import map_episodes

        playlist_info = {
            "id": "PLTEST12345678",
            "title": "Test",
            "entries": [
                {"_type": "url", "id": "not-a-video-id", "title": "Bad"},
                {"_type": "url", "id": "GOODVID1234", "title": "Good"},  # 11 chars
            ],
        }

        _, episodes = map_episodes(playlist_info, "PLTEST12345678")

        assert len(episodes) == 1
        assert episodes[0].video_id == "GOODVID1234"

    def test_drops_entries_without_title(self):
        from app.services.ytdlp.mapping import map_episodes

        playlist_info = {
            "id": "PLTEST12345678",
            "title": "Test",
            "entries": [
                {"_type": "url", "id": "EP1VID12345", "title": ""},
                {"_type": "url", "id": "EP2VID12345", "title": "Has Title"},
            ],
        }

        _, episodes = map_episodes(playlist_info, "PLTEST12345678")

        assert len(episodes) == 1
        assert episodes[0].video_id == "EP2VID12345"