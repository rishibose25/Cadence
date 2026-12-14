"""Unit tests for yt-dlp validation module (E2)."""

import pytest

from app.services.ytdlp.validation import (
    ValidatedVideoId,
    ValidatedPlaylistId,
    ValidatedSearchQuery,
    ValidatedResolveParams,
    SearchKind,
    SearchSort,
    VIDEO_ID_RE,
    PLAYLIST_ID_RE,
    validate_no_raw_url,
    build_music_search_url,
)


class TestVideoIdValidation:
    def test_valid_video_id(self):
        vid = ValidatedVideoId.parse("YE7VzlLtp-4")
        assert vid.video_id == "YE7VzlLtp-4"
        assert vid.canonical_url() == "https://www.youtube.com/watch?v=YE7VzlLtp-4"

    def test_invalid_video_id_too_short(self):
        with pytest.raises(ValueError, match="Invalid video_id format"):
            ValidatedVideoId.parse("short")

    def test_invalid_video_id_wrong_chars(self):
        with pytest.raises(ValueError, match="Invalid video_id format"):
            ValidatedVideoId.parse("YE7VzlLtp@4")

    def test_video_id_regex_matches_valid(self):
        assert VIDEO_ID_RE.fullmatch("YE7VzlLtp-4")
        assert VIDEO_ID_RE.fullmatch("abcdefghijk")
        assert VIDEO_ID_RE.fullmatch("ABCDEFGHIJK")

    def test_video_id_regex_rejects_invalid(self):
        assert not VIDEO_ID_RE.fullmatch("short")
        assert not VIDEO_ID_RE.fullmatch("YE7VzlLtp@4")
        assert not VIDEO_ID_RE.fullmatch("")


class TestPlaylistIdValidation:
    def test_valid_pl_playlist(self):
        pid = ValidatedPlaylistId.parse("PLxO4C9zQ2kX7Zq9qz8b0qCwYrJkLmN1oP")
        assert pid.playlist_id == "PLxO4C9zQ2kX7Zq9qz8b0qCwYrJkLmN1oP"
        assert pid.canonical_url() == "https://www.youtube.com/playlist?list=PLxO4C9zQ2kX7Zq9qz8b0qCwYrJkLmN1oP"

    def test_valid_uu_uploads(self):
        pid = ValidatedPlaylistId.parse("UUqECaJ8Gagnn7YCbPEzWH6g")
        assert pid.playlist_id == "UUqECaJ8Gagnn7YCbPEzWH6g"

    def test_valid_olak_album(self):
        pid = ValidatedPlaylistId.parse("OLAK5uy_xyz1234567890")
        assert pid.playlist_id == "OLAK5uy_xyz1234567890"

    def test_invalid_playlist_id(self):
        with pytest.raises(ValueError, match="Invalid playlist_id format"):
            ValidatedPlaylistId.parse("invalid")


class TestSearchQueryValidation:
    def test_valid_query(self):
        q = ValidatedSearchQuery.parse("radiohead creep", kind="music", limit=10, sort="relevance")
        assert q.query == "radiohead creep"
        assert q.kind == SearchKind.MUSIC
        assert q.limit == 10
        assert q.sort == SearchSort.RELEVANCE

    def test_query_strips_control_chars(self):
        q = ValidatedSearchQuery.parse("radio\x00head\tcreep\n", kind="all")
        assert "\x00" not in q.query
        assert q.query == "radiohead creep"

    def test_query_collapses_whitespace(self):
        q = ValidatedSearchQuery.parse("  radiohead   creep  ")
        assert q.query == "radiohead creep"

    def test_query_rejects_empty_after_sanitization(self):
        with pytest.raises(ValueError, match="Query must not be empty"):
            ValidatedSearchQuery.parse("\x00\x01\t\n  ")

    def test_query_rejects_too_long(self):
        long_q = "a" * 201
        with pytest.raises(ValueError, match="Query too long"):
            ValidatedSearchQuery.parse(long_q)

    def test_invalid_kind(self):
        with pytest.raises(ValueError, match="Invalid kind"):
            ValidatedSearchQuery.parse("test", kind="invalid")

    def test_invalid_limit(self):
        with pytest.raises(ValueError, match="Limit must be an integer between 1 and 50"):
            ValidatedSearchQuery.parse("test", limit=0)
        with pytest.raises(ValueError, match="Limit must be an integer between 1 and 50"):
            ValidatedSearchQuery.parse("test", limit=51)

    def test_invalid_sort(self):
        with pytest.raises(ValueError, match="Invalid sort"):
            ValidatedSearchQuery.parse("test", sort="invalid")

    def test_ytsearch_prefix(self):
        q = ValidatedSearchQuery.parse("radiohead", limit=5)
        assert q.ytsearch_prefix() == "ytsearch5:radiohead"


class TestResolveParamsValidation:
    def test_valid_resolve_params(self):
        p = ValidatedResolveParams.parse("YE7VzlLtp-4", kind="music", quality="high", accept_codecs="opus,aac")
        assert p.video_id == "YE7VzlLtp-4"
        assert p.kind == "music"
        assert p.quality == "high"
        assert p.accept_codecs == ["opus", "aac"]

    def test_invalid_kind(self):
        with pytest.raises(ValueError, match="kind must be 'music' or 'podcast'"):
            ValidatedResolveParams.parse("YE7VzlLtp-4", kind="invalid")

    def test_invalid_quality(self):
        with pytest.raises(ValueError, match="quality must be one of"):
            ValidatedResolveParams.parse("YE7VzlLtp-4", quality="invalid")

    def test_accept_codecs_parsing(self):
        p = ValidatedResolveParams.parse("YE7VzlLtp-4", accept_codecs=" opus , aac , vorbis ")
        assert p.accept_codecs == ["opus", "aac", "vorbis"]

    def test_canonical_url(self):
        p = ValidatedResolveParams.parse("YE7VzlLtp-4")
        assert p.canonical_url() == "https://www.youtube.com/watch?v=YE7VzlLtp-4"


class TestRawUrlRejection:
    def test_rejects_youtube_com_url(self):
        with pytest.raises(ValueError, match="must be an ID or query, not a raw URL"):
            validate_no_raw_url("https://www.youtube.com/watch?v=YE7VzlLtp-4", "video_id")

    def test_rejects_youtu_be_url(self):
        with pytest.raises(ValueError, match="must be an ID or query, not a raw URL"):
            validate_no_raw_url("https://youtu.be/YE7VzlLtp-4", "video_id")

    def test_rejects_music_youtube_com_url(self):
        with pytest.raises(ValueError, match="must be an ID or query, not a raw URL"):
            validate_no_raw_url("https://music.youtube.com/watch?v=YE7VzlLtp-4", "video_id")

    def test_allows_plain_id(self):
        # Should not raise
        validate_no_raw_url("YE7VzlLtp-4", "video_id")
        validate_no_raw_url("radiohead creep", "query")


class TestMusicSearchUrl:
    def test_build_music_search_url(self):
        url = build_music_search_url("radiohead creep")
        assert url == "https://music.youtube.com/search?q=radiohead+creep"

    def test_build_music_search_url_special_chars(self):
        url = build_music_search_url("radiohead & crepe")
        assert url == "https://music.youtube.com/search?q=radiohead+%26+crepe"