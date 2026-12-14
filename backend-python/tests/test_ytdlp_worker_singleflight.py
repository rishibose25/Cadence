"""Tests for yt-dlp worker pool single-flight and timeout behavior (E2)."""

import asyncio
import pytest
from concurrent.futures import ThreadPoolExecutor
from unittest.mock import AsyncMock, MagicMock, patch

from app.config import Settings
from app.services.ytdlp.worker import YtdlpWorkerPool, WorkerStats
from app.services.ytdlp.validation import ValidatedResolveParams, ValidatedSearchQuery


@pytest.fixture
def settings():
    return Settings(
        ytdlp_enabled=True,
        ytdlp_workers=1,
        ytdlp_request_timeout_s=5.0,
        ytdlp_socket_timeout_s=10.0,
    )


class TestWorkerPoolSingleflight:
    @pytest.fixture
    async def pool(self, settings):
        # Use ThreadPoolExecutor for tests to avoid pickling issues with mocks
        with patch("app.services.ytdlp.worker.ProcessPoolExecutor", ThreadPoolExecutor):
            pool = YtdlpWorkerPool(settings)
            await pool.start()
            yield pool
            await pool.stop()

    async def test_singleflight_deduplicates_identical_resolve(self, pool):
        """Identical concurrent resolves should execute only once."""
        call_count = 0

        def mock_resolve(*args, **kwargs):
            nonlocal call_count
            call_count += 1
            import time
            time.sleep(0.1)
            return {"id": "TEST1234567", "title": "Test", "formats": []}

        with patch("app.services.ytdlp.client.resolve_video", side_effect=mock_resolve):
            params = ValidatedResolveParams.parse("TEST1234567", kind="music", quality="high")

            # Launch 3 concurrent requests
            results = await asyncio.gather(
                pool.run_resolve(params),
                pool.run_resolve(params),
                pool.run_resolve(params),
            )

            # All should return same result
            assert len(results) == 3
            assert all(r == results[0] for r in results)
            # Function should only be called once
            assert call_count == 1
            assert pool.get_stats().singleflight_hits == 2

    async def test_singleflight_deduplicates_identical_search(self, pool):
        call_count = 0

        def mock_search(*args, **kwargs):
            nonlocal call_count
            call_count += 1
            import time
            time.sleep(0.1)
            return {"entries": []}

        with patch("app.services.ytdlp.client.search_ytsearch", side_effect=mock_search):
            query = ValidatedSearchQuery.parse("test query", kind="all", limit=10)

            results = await asyncio.gather(
                pool.run_search(query),
                pool.run_search(query),
            )

            assert len(results) == 2
            assert call_count == 1
            assert pool.get_stats().singleflight_hits == 1

    async def test_different_params_not_deduplicated(self, pool):
        call_count = 0

        def mock_resolve(*args, **kwargs):
            nonlocal call_count
            call_count += 1
            import time
            time.sleep(0.05)
            return {"id": "TEST1234567", "title": "Test", "formats": []}

        with patch("app.services.ytdlp.client.resolve_video", side_effect=mock_resolve):
            params1 = ValidatedResolveParams.parse("TEST1234567", kind="music", quality="high")
            params2 = ValidatedResolveParams.parse("TEST1234567", kind="podcast", quality="high")  # different kind

            results = await asyncio.gather(
                pool.run_resolve(params1),
                pool.run_resolve(params2),
            )

            assert call_count == 2

    async def test_timeout_increments_stats(self, pool):
        def slow_resolve(*args, **kwargs):
            import time
            time.sleep(10)  # longer than pool timeout

        with patch("app.services.ytdlp.client.resolve_video", side_effect=slow_resolve):
            params = ValidatedResolveParams.parse("TEST1234567", kind="music", quality="high")

            with pytest.raises(TimeoutError):
                await pool.run_resolve(params)

            stats = pool.get_stats()
            assert stats.timeouts == 1
            assert stats.total_calls == 1

    async def test_error_increments_stats(self, pool):
        def failing_resolve(*args, **kwargs):
            raise RuntimeError("Simulated failure")

        with patch("app.services.ytdlp.client.resolve_video", side_effect=failing_resolve):
            params = ValidatedResolveParams.parse("TEST1234567", kind="music", quality="high")

            with pytest.raises(RuntimeError):
                await pool.run_resolve(params)

            stats = pool.get_stats()
            assert stats.errors == 1
            assert stats.total_calls == 1


class TestWorkerPoolRecycle:
    async def test_recycle_after_consecutive_timeouts(self, settings):
        # Reduce threshold for test
        with patch("app.services.ytdlp.worker.ProcessPoolExecutor", ThreadPoolExecutor):
            pool = YtdlpWorkerPool(settings)
            pool._max_consecutive_timeouts = 2
            await pool.start()

            def slow_resolve(*args, **kwargs):
                import time
                time.sleep(10)

            with patch("app.services.ytdlp.client.resolve_video", side_effect=slow_resolve):
                params = ValidatedResolveParams.parse("TEST1234567", kind="music", quality="high")

                # First timeout
                with pytest.raises(TimeoutError):
                    await pool.run_resolve(params)
                assert pool._consecutive_timeouts == 1

                # Second timeout -> should recycle
                with pytest.raises(TimeoutError):
                    await pool.run_resolve(params)
                # Pool should have been recycled (consecutive timeouts reset)
                assert pool._consecutive_timeouts == 0
                assert pool.get_stats().pool_recycles == 1

            await pool.stop()