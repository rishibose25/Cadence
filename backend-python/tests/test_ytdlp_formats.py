"""Unit tests for yt-dlp format filtering and ranking (E2)."""

import pytest

from app.services.ytdlp.formats import (
    AudioFormat,
    filter_audio_only,
    rank_formats,
    select_best_format,
    TIER_TARGET_KBPS,
    DEFAULT_CODEC_PREF,
)


def make_format(
    format_id: str,
    acodec: str,
    vcodec: str | None,
    ext: str,
    abr: int | None = None,
    tbr: int | None = None,
    asr: int | None = None,
    filesize: int | None = None,
    filesize_approx: int | None = None,
) -> dict:
    return {
        "format_id": format_id,
        "url": "https://example.com/audio.webm",
        "acodec": acodec,
        "vcodec": vcodec,
        "ext": ext,
        "abr": abr,
        "tbr": tbr,
        "asr": asr,
        "filesize": filesize,
        "filesize_approx": filesize_approx,
        "http_headers": {"User-Agent": "test"},
    }


class TestFilterAudioOnly:
    def test_filters_audio_only_formats(self):
        formats = [
            make_format("251", "opus", "none", "webm", abr=160),
            make_format("140", "mp4a.40.2", "none", "m4a", abr=128),
            make_format("249", "opus", "none", "webm", abr=70),
        ]
        audio = filter_audio_only(formats)
        assert len(audio) == 3
        assert all(f.is_audio_only for f in audio)

    def test_excludes_video_formats(self):
        formats = [
            make_format("251", "opus", "none", "webm", abr=160),
            make_format("137", "none", "avc1.640028", "mp4", abr=None),  # video only
            make_format("22", "mp4a.40.2", "avc1.64001F", "mp4", abr=128),  # muxed
        ]
        audio = filter_audio_only(formats)
        assert len(audio) == 1
        assert audio[0].format_id == "251"

    def test_excludes_no_audio(self):
        formats = [
            make_format("137", "none", "avc1.640028", "mp4"),
        ]
        audio = filter_audio_only(formats)
        assert len(audio) == 0

    def test_excludes_no_url(self):
        formats = [
            {**make_format("251", "opus", "none", "webm", abr=160), "url": ""},
            {**make_format("251", "opus", "none", "webm", abr=160), "url": None},
        ]
        audio = filter_audio_only(formats)
        assert len(audio) == 0

    def test_normalizes_codec_family(self):
        fmt = make_format("251", "opus", "none", "webm", abr=160)
        audio = filter_audio_only([fmt])[0]
        assert audio.codec_family == "opus"

        fmt2 = make_format("140", "mp4a.40.2", "none", "m4a", abr=128)
        audio2 = filter_audio_only([fmt2])[0]
        assert audio2.codec_family == "aac"

        fmt3 = make_format("250", "vorbis", "none", "webm", abr=100)
        audio3 = filter_audio_only([fmt3])[0]
        assert audio3.codec_family == "vorbis"


class TestRankFormats:
    def test_ranks_by_codec_preference_then_bitrate(self):
        formats = [
            make_format("140", "mp4a.40.2", "none", "m4a", abr=128),  # aac
            make_format("251", "opus", "none", "webm", abr=160),       # opus (preferred)
            make_format("250", "opus", "none", "webm", abr=100),       # opus lower bitrate
            make_format("249", "opus", "none", "webm", abr=70),        # opus lowest
        ]
        audio = filter_audio_only(formats)
        ranked = rank_formats(audio, tier="high")  # target 192

        # opus preferred over aac; within opus, closest to 192 first
        assert ranked[0].format_id == "251"  # opus 160 (closest to 192)
        assert ranked[1].format_id == "250"  # opus 100
        assert ranked[2].format_id == "249"  # opus 70
        assert ranked[3].format_id == "140"  # aac 128

    def test_accept_codecs_overrides_default(self):
        formats = [
            make_format("251", "opus", "none", "webm", abr=160),
            make_format("140", "mp4a.40.2", "none", "m4a", abr=128),
        ]
        audio = filter_audio_only(formats)
        # Client prefers aac over opus
        ranked = rank_formats(audio, tier="high", accept_codecs=["aac", "opus"])
        assert ranked[0].format_id == "140"  # aac now first

    def test_tier_best_picks_highest_bitrate(self):
        formats = [
            make_format("251", "opus", "none", "webm", abr=160),
            make_format("250", "opus", "none", "webm", abr=100),
        ]
        audio = filter_audio_only(formats)
        ranked = rank_formats(audio, tier="best")
        assert ranked[0].format_id == "251"  # highest bitrate

    def test_tier_low_picks_closest_to_64(self):
        formats = [
            make_format("251", "opus", "none", "webm", abr=160),
            make_format("250", "opus", "none", "webm", abr=70),
            make_format("249", "opus", "none", "webm", abr=50),
        ]
        audio = filter_audio_only(formats)
        ranked = rank_formats(audio, tier="low")
        assert ranked[0].format_id == "250"  # 70 closest to 64

    def test_unknown_codec_ranks_last(self):
        formats = [
            make_format("xxx", "unknown_codec", "none", "webm", abr=200),
            make_format("251", "opus", "none", "webm", abr=160),
        ]
        audio = filter_audio_only(formats)
        ranked = rank_formats(audio, tier="high")
        assert ranked[0].format_id == "251"
        assert ranked[1].format_id == "xxx"

    def test_filesize_known_ranks_higher(self):
        formats = [
            make_format("251", "opus", "none", "webm", abr=160, filesize=None),
            make_format("250", "opus", "none", "webm", abr=160, filesize=4000000),
        ]
        audio = filter_audio_only(formats)
        ranked = rank_formats(audio, tier="high")
        # Same codec, same bitrate -> filesize known wins
        assert ranked[0].format_id == "250"

    def test_empty_list_returns_empty(self):
        ranked = rank_formats([], tier="high")
        assert ranked == []


class TestSelectBestFormat:
    def test_returns_top_ranked(self):
        formats = [
            make_format("251", "opus", "none", "webm", abr=160),
            make_format("140", "mp4a.40.2", "none", "m4a", abr=128),
        ]
        audio = filter_audio_only(formats)
        best = select_best_format(audio, tier="high")
        assert best is not None
        assert best.format_id == "251"

    def test_returns_none_for_empty(self):
        best = select_best_format([], tier="high")
        assert best is None


class TestTierTargets:
    def test_tier_targets_defined(self):
        assert TIER_TARGET_KBPS["low"] == 64
        assert TIER_TARGET_KBPS["normal"] == 128
        assert TIER_TARGET_KBPS["high"] == 192
        assert TIER_TARGET_KBPS["best"] is None

    def test_default_codec_pref_order(self):
        assert DEFAULT_CODEC_PREF[0] == "opus"
        assert DEFAULT_CODEC_PREF[1] == "aac"
        assert "vorbis" in DEFAULT_CODEC_PREF
        assert "mp3" in DEFAULT_CODEC_PREF