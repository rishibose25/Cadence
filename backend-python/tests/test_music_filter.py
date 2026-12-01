from app.schemas.track import (
    AlbumRef,
    ArtistRef,
    PlaylistSummary,
    ResultType,
    SearchResponse,
    SourceType,
    Track,
)
from app.services.music_filter import (
    MusicFilter,
    MusicFilterPolicy,
    parse_duration_seconds,
)


def _sample_track(
    *,
    source_id: str = "abc123",
    result_type: ResultType = ResultType.SONG,
    duration_seconds: int | None = 215,
    badge_label: str | None = None,
) -> Track:
    return Track(
        id=f"ytm:{source_id}",
        source=SourceType.YOUTUBE_MUSIC,
        source_id=source_id,
        result_type=result_type,
        title="Sample Track",
        artists=[ArtistRef(id="art_1", name="Artist One")],
        album=AlbumRef(id="alb_1", title="Album One"),
        duration_seconds=duration_seconds,
        is_audio_only=True,
        badge_label=badge_label,
    )


def test_default_filter_allows_standard_songs_under_12_minutes() -> None:
    mf = MusicFilter()
    assert mf.is_allowed(_sample_track(duration_seconds=215)) is True
    assert mf.is_allowed(_sample_track(duration_seconds=720)) is True


def test_default_filter_excludes_videos_podcasts_lives_and_long_mixes() -> None:
    mf = MusicFilter()
    assert mf.is_allowed(_sample_track(result_type=ResultType.VIDEO)) is False
    assert mf.is_allowed(_sample_track(result_type=ResultType.PODCAST_SHOW)) is False
    assert mf.is_allowed(_sample_track(result_type=ResultType.PODCAST_EPISODE)) is False
    assert mf.is_allowed(_sample_track(duration_seconds=721)) is False
    assert mf.is_allowed(_sample_track(duration_seconds=200), is_live=True) is False


def test_include_music_videos_policy_allows_videos_with_audio_only_badge() -> None:
    mf = MusicFilter(MusicFilterPolicy(include_music_videos=True))
    raw_omv = {
        "videoId": "vid_99",
        "title": "Neon Stage (Official Music Video)",
        "resultType": "video",
        "videoType": "MUSIC_VIDEO_TYPE_OMV",
        "duration": "4:12",
        "artists": [{"id": "a1", "name": "Kestrel"}],
    }
    normalized = mf.normalize_ytm_item(raw_omv)
    assert normalized is not None
    assert normalized.result_type == ResultType.VIDEO
    assert normalized.is_audio_only is True
    assert normalized.badge_label == "Video"
    assert normalized.duration_seconds == 252


def test_normalize_ytm_item_rejects_live_and_podcast_uploads() -> None:
    mf = MusicFilter()
    assert mf.normalize_ytm_item({"videoId": "live1", "title": "24/7 Radio", "duration": "LIVE"}) is None
    assert (
        mf.normalize_ytm_item(
            {
                "videoId": "ep1",
                "title": "Podcast Ep",
                "resultType": "episode",
                "duration_seconds": 300,
            }
        )
        is None
    )
    assert (
        mf.normalize_ytm_item(
            {
                "videoId": "mix1",
                "title": "2 Hour Deep Set",
                "resultType": "song",
                "duration": "2:05:00",
            }
        )
        is None
    )


def test_parse_duration_handles_mm_ss_hh_mm_ss_and_live() -> None:
    assert parse_duration_seconds({"duration": "3:56"}) == (236, False)
    assert parse_duration_seconds({"duration": "1:02:03"}) == (3723, False)
    assert parse_duration_seconds({"duration": "LIVE"}) == (None, True)


def test_apply_to_search_and_playlist_recomputes_clean_lists() -> None:
    mf = MusicFilter()
    song = _sample_track(source_id="s1", duration_seconds=210)
    video = _sample_track(source_id="v1", result_type=ResultType.VIDEO, duration_seconds=220)
    long_mix = _sample_track(source_id="m1", duration_seconds=1800)

    search_out = mf.apply_to_search(SearchResponse(query="test", items=[song, video, long_mix]))
    assert search_out.music_filter_applied is True
    assert [t.source_id for t in search_out.items] == ["s1"]

    playlist_out = mf.apply_to_playlist(
        PlaylistSummary(
            id="ytm:pl1",
            source=SourceType.YOUTUBE_MUSIC,
            source_id="pl1",
            title="Mix",
            track_count=3,
            tracks=[song, video, long_mix],
        )
    )
    assert playlist_out.music_filter_applied is True
    assert playlist_out.track_count == 1
    assert [t.source_id for t in playlist_out.tracks] == ["s1"]


def test_podcast_filtering_strict_isolation_vs_explicit_podcast_mode() -> None:
    music_only = MusicFilter()
    podcast_only = MusicFilter(
        MusicFilterPolicy(
            allow_podcasts=True,
            only_podcasts=True,
            podcast_max_duration_seconds=36000,
        )
    )

    raw_show = {
        "browseId": "MPSPshow_1",
        "title": "Deep Sound Design",
        "resultType": "podcast",
        "author": "Studio Collective",
    }
    raw_episode = {
        "videoId": "ep_42",
        "title": "Mastering Tape Saturation",
        "resultType": "episode",
        "videoType": "MUSIC_VIDEO_TYPE_PODCAST_EPISODE",
        "duration": "1:18:00",
        "category": "Episodes",
    }
    raw_live_podcast = {
        "videoId": "ep_live",
        "title": "Live Q&A",
        "resultType": "episode",
        "duration": "LIVE",
        "isLive": True,
    }
    raw_song = {
        "videoId": "song_10",
        "title": "Midnight Echo",
        "resultType": "song",
        "duration": "3:45",
    }

    # Music-only policy must reject shows, episodes, and podcast categories even under 12m
    assert music_only.normalize_ytm_item(raw_show) is None
    assert music_only.normalize_ytm_item(raw_episode) is None
    assert music_only.normalize_ytm_item({**raw_episode, "duration": "8:00"}) is None
    assert music_only.normalize_ytm_item(raw_song) is not None

    # Isolated podcast mode accepts shows & long episodes, rejects live streams and music songs
    show = podcast_only.normalize_ytm_item(raw_show)
    episode = podcast_only.normalize_ytm_item(raw_episode)
    assert show is not None and show.result_type == ResultType.PODCAST_SHOW
    assert episode is not None and episode.result_type == ResultType.PODCAST_EPISODE
    assert episode.duration_seconds == 4680
    assert podcast_only.normalize_ytm_item(raw_live_podcast) is None
    assert podcast_only.normalize_ytm_item(raw_song) is None

