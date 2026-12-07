import json
import logging

from app.services.playback_trace import emit_server_trace, redact_url


def test_redact_url_strips_path_query_and_signatures():
    raw = "https://cdn.licensed-catalog.example/media/ep101.m4a?sig=SUPERSECRET&token=XYZ#frag"
    assert redact_url(raw) == "https://cdn.licensed-catalog.example/<redacted>"
    assert redact_url("") == "none"
    assert redact_url(None) == "none"


def test_emit_server_trace_emits_redacted_jsonl(caplog):
    caplog.set_level(logging.INFO, logger="cadence.playback_trace")
    payload = emit_server_trace(
        "playback_resolve_complete",
        track_id="licensed:ep101",
        upstream_status=200,
        bytes_streamed=0,
        elapsed_ms=34,
        playback_uri="https://cdn.licensed-catalog.example/audio/ep101.m4a?token=SECRET_TOKEN",
        error="Authorization: Bearer ABCDEF123456 failed for https://cdn.licensed-catalog.example/x?sig=999",
    )

    assert payload["category"] == "SERVER"
    assert payload["event"] == "playback_resolve_complete"
    assert payload["playback_uri"] == "https://cdn.licensed-catalog.example/<redacted>"
    assert "SECRET_TOKEN" not in json.dumps(payload)
    assert "ABCDEF123456" not in json.dumps(payload)
    assert "sig=999" not in json.dumps(payload)

    trace_records = [r for r in caplog.records if r.name == "cadence.playback_trace"]
    assert len(trace_records) == 1
    parsed = json.loads(trace_records[0].getMessage())
    assert parsed["track_id"] == "licensed:ep101"
    assert parsed["elapsed_ms"] == 34
