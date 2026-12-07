"""Versioned TransitionHints data contract and Draft 2020-12 schema validation.

Matches `/contracts/transition_hints.schema.json` (schema_version = 1) and the Rust
`cadence_crossfade::contracts::TransitionHints` deserializer field-for-field.

This module uses only the Python standard library so contract serialization and
validation always work, and additionally delegates to `jsonschema.Draft202012Validator`
whenever the `jsonschema` package is installed.
"""

from __future__ import annotations

import json
import math
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Literal

ANALYSIS_SCHEMA_VERSION = 1

IntroKind = Literal["instrumental", "vocal", "sparse", "full", "silence"]
OutroKind = Literal["fade", "hard", "ring"]

VALID_INTRO_KINDS: frozenset[str] = frozenset(
    {"instrumental", "vocal", "sparse", "full", "silence"}
)
VALID_OUTRO_KINDS: frozenset[str] = frozenset({"fade", "hard", "ring"})


class SchemaValidationError(ValueError):
    """Raised when a TransitionHints payload violates transition_hints.schema.json."""


def _r6(value: float) -> float:
    """Round finite floats to 6 decimal places for deterministic cross-platform JSON."""
    if not math.isfinite(value):
        raise SchemaValidationError(f"Non-finite float value in TransitionHints: {value!r}")
    rounded = round(float(value), 6)
    # Normalize -0.0 to 0.0 for byte-identical JSON output.
    return 0.0 if rounded == 0.0 else rounded


@dataclass(frozen=True, slots=True)
class LoudnessHints:
    integrated_lufs: float
    true_peak_dbtp: float

    def to_dict(self) -> dict[str, Any]:
        return {
            "integrated_lufs": _r6(self.integrated_lufs),
            "true_peak_dbtp": _r6(self.true_peak_dbtp),
        }


@dataclass(frozen=True, slots=True)
class TrimHints:
    lead_in_s: float
    lead_out_s: float
    threshold_dbfs: float = -60.0

    def to_dict(self) -> dict[str, Any]:
        return {
            "lead_in_s": _r6(self.lead_in_s),
            "lead_out_s": _r6(self.lead_out_s),
            "threshold_dbfs": _r6(self.threshold_dbfs),
        }


@dataclass(frozen=True, slots=True)
class TempoCandidate:
    bpm: float
    confidence: float

    def to_dict(self) -> dict[str, Any]:
        return {
            "bpm": _r6(self.bpm),
            "confidence": _r6(self.confidence),
        }


@dataclass(frozen=True, slots=True)
class TempoSectionHints:
    bpm: float
    confidence: float
    candidates: tuple[TempoCandidate, ...]

    def to_dict(self) -> dict[str, Any]:
        return {
            "bpm": _r6(self.bpm),
            "confidence": _r6(self.confidence),
            "candidates": [c.to_dict() for c in self.candidates],
        }


@dataclass(frozen=True, slots=True)
class TempoHints:
    head: TempoSectionHints
    tail: TempoSectionHints

    def to_dict(self) -> dict[str, Any]:
        return {
            "head": self.head.to_dict(),
            "tail": self.tail.to_dict(),
        }


@dataclass(frozen=True, slots=True)
class BeatHints:
    beats_per_bar: int
    head_downbeats_s: tuple[float, ...]
    tail_downbeats_s: tuple[float, ...]

    def to_dict(self) -> dict[str, Any]:
        return {
            "beats_per_bar": int(self.beats_per_bar),
            "head_downbeats_s": [_r6(t) for t in self.head_downbeats_s],
            "tail_downbeats_s": [_r6(t) for t in self.tail_downbeats_s],
        }


@dataclass(frozen=True, slots=True)
class EnergyHints:
    hop_s: float
    head_rms_db: tuple[float, ...]
    tail_rms_db: tuple[float, ...]

    def to_dict(self) -> dict[str, Any]:
        return {
            "hop_s": _r6(self.hop_s),
            "head_rms_db": [_r6(v) for v in self.head_rms_db],
            "tail_rms_db": [_r6(v) for v in self.tail_rms_db],
        }


@dataclass(frozen=True, slots=True)
class BassHints:
    low_band_energy_ratio: float
    kick_dominant: bool

    def to_dict(self) -> dict[str, Any]:
        return {
            "low_band_energy_ratio": _r6(self.low_band_energy_ratio),
            "kick_dominant": bool(self.kick_dominant),
        }


@dataclass(frozen=True, slots=True)
class IntroHints:
    end_s: float
    kind: IntroKind

    def to_dict(self) -> dict[str, Any]:
        return {
            "end_s": _r6(self.end_s),
            "kind": self.kind,
        }


@dataclass(frozen=True, slots=True)
class OutroHints:
    start_s: float
    kind: OutroKind

    def to_dict(self) -> dict[str, Any]:
        return {
            "start_s": _r6(self.start_s),
            "kind": self.kind,
        }


@dataclass(frozen=True, slots=True)
class AnalysisInfo:
    version: str
    method: str
    overall_confidence: float

    def to_dict(self) -> dict[str, Any]:
        return {
            "version": self.version,
            "method": self.method,
            "overall_confidence": _r6(self.overall_confidence),
        }


@dataclass(frozen=True, slots=True)
class TransitionHints:
    content_id: str
    sample_rate: int
    duration_s: float
    loudness: LoudnessHints
    trim: TrimHints
    tempo: TempoHints
    beats: BeatHints
    energy: EnergyHints
    bass: BassHints
    intro: IntroHints
    outro: OutroHints
    analysis: AnalysisInfo
    schema_version: int = ANALYSIS_SCHEMA_VERSION
    gapless_group_id: str | None = None
    is_continuous_mix: bool = False

    def to_dict(self) -> dict[str, Any]:
        return {
            "schema_version": int(self.schema_version),
            "content_id": self.content_id,
            "sample_rate": int(self.sample_rate),
            "duration_s": _r6(self.duration_s),
            "loudness": self.loudness.to_dict(),
            "trim": self.trim.to_dict(),
            "tempo": self.tempo.to_dict(),
            "beats": self.beats.to_dict(),
            "energy": self.energy.to_dict(),
            "bass": self.bass.to_dict(),
            "intro": self.intro.to_dict(),
            "outro": self.outro.to_dict(),
            "analysis": self.analysis.to_dict(),
            "gapless_group_id": self.gapless_group_id,
            "is_continuous_mix": bool(self.is_continuous_mix),
        }

    def to_canonical_json(self, *, validate: bool = True) -> str:
        """Serialize to deterministic UTF-8 JSON matching Rust deserialization."""
        payload = self.to_dict()
        if validate:
            validate_transition_hints_dict(payload)
        return json.dumps(payload, separators=(",", ":"), ensure_ascii=False, allow_nan=False)


def default_schema_path() -> Path:
    """Locate `/contracts/transition_hints.schema.json` from this repository layout."""
    return Path(__file__).resolve().parents[3] / "contracts" / "transition_hints.schema.json"


def load_committed_schema(schema_path: Path | None = None) -> dict[str, Any]:
    """Load the committed JSON Schema Draft 2020-12 file."""
    path = schema_path or default_schema_path()
    return json.loads(path.read_text(encoding="utf-8"))


def _is_int(v: Any) -> bool:
    return isinstance(v, int) and not isinstance(v, bool)


def _is_num(v: Any) -> bool:
    return isinstance(v, (int, float)) and not isinstance(v, bool) and math.isfinite(float(v))


def _check_keys(
    obj: Any,
    name: str,
    required: set[str],
    optional: set[str] | None = None,
) -> dict[str, Any]:
    if not isinstance(obj, dict):
        raise SchemaValidationError(f"{name} must be an object")
    allowed = required | (optional or set())
    missing = required - obj.keys()
    if missing:
        raise SchemaValidationError(f"{name} missing required keys: {sorted(missing)}")
    extra = obj.keys() - allowed
    if extra:
        raise SchemaValidationError(f"{name} has disallowed additional properties: {sorted(extra)}")
    return obj


def _check_range(
    val: Any,
    name: str,
    *,
    minimum: float | None = None,
    exclusive_minimum: float | None = None,
    maximum: float | None = None,
    integer: bool = False,
) -> float:
    if integer:
        if not _is_int(val):
            raise SchemaValidationError(f"{name} must be an integer, got {val!r}")
    elif not _is_num(val):
        raise SchemaValidationError(f"{name} must be a finite number, got {val!r}")
    fval = float(val)
    if minimum is not None and fval < minimum:
        raise SchemaValidationError(f"{name}={fval} < minimum {minimum}")
    if exclusive_minimum is not None and fval <= exclusive_minimum:
        raise SchemaValidationError(f"{name}={fval} <= exclusiveMinimum {exclusive_minimum}")
    if maximum is not None and fval > maximum:
        raise SchemaValidationError(f"{name}={fval} > maximum {maximum}")
    return fval


def _validate_tempo_section(section: Any, path: str) -> None:
    obj = _check_keys(section, path, {"bpm", "confidence", "candidates"})
    _check_range(obj["bpm"], f"{path}.bpm", minimum=0.0, maximum=400.0)
    _check_range(obj["confidence"], f"{path}.confidence", minimum=0.0, maximum=1.0)
    cands = obj["candidates"]
    if not isinstance(cands, list):
        raise SchemaValidationError(f"{path}.candidates must be a list")
    for idx, cand in enumerate(cands):
        cobj = _check_keys(cand, f"{path}.candidates[{idx}]", {"bpm", "confidence"})
        _check_range(
            cobj["bpm"],
            f"{path}.candidates[{idx}].bpm",
            exclusive_minimum=0.0,
            maximum=400.0,
        )
        _check_range(
            cobj["confidence"],
            f"{path}.candidates[{idx}].confidence",
            minimum=0.0,
            maximum=1.0,
        )


def validate_transition_hints_dict(
    payload: dict[str, Any],
    *,
    schema_path: Path | None = None,
) -> None:
    """Validate a TransitionHints dict against `transition_hints.schema.json` + semantic invariants.

    Runs a zero-dependency structural & domain check first, and when `jsonschema` is installed,
    also runs `Draft202012Validator` against the committed JSON Schema file.
    """
    root = _check_keys(
        payload,
        "TransitionHints",
        required={
            "schema_version",
            "content_id",
            "sample_rate",
            "duration_s",
            "loudness",
            "trim",
            "tempo",
            "beats",
            "energy",
            "bass",
            "intro",
            "outro",
            "analysis",
        },
        optional={"gapless_group_id", "is_continuous_mix"},
    )

    if not _is_int(root["schema_version"]) or root["schema_version"] != ANALYSIS_SCHEMA_VERSION:
        raise SchemaValidationError(
            f"schema_version must be {ANALYSIS_SCHEMA_VERSION}, got {root['schema_version']!r}"
        )
    if not isinstance(root["content_id"], str) or len(root["content_id"]) < 1:
        raise SchemaValidationError("content_id must be a non-empty string")
    _check_range(root["sample_rate"], "sample_rate", minimum=8000, maximum=384000, integer=True)
    duration_s = _check_range(root["duration_s"], "duration_s", exclusive_minimum=0.0)

    loudness = _check_keys(root["loudness"], "loudness", {"integrated_lufs", "true_peak_dbtp"})
    _check_range(
        loudness["integrated_lufs"], "loudness.integrated_lufs", minimum=-70.0, maximum=0.0
    )
    _check_range(
        loudness["true_peak_dbtp"], "loudness.true_peak_dbtp", minimum=-120.0, maximum=12.0
    )

    trim = _check_keys(
        root["trim"], "trim", {"lead_in_s", "lead_out_s"}, optional={"threshold_dbfs"}
    )
    lead_in = _check_range(trim["lead_in_s"], "trim.lead_in_s", minimum=0.0)
    lead_out = _check_range(trim["lead_out_s"], "trim.lead_out_s", minimum=0.0)
    if lead_in + lead_out > duration_s + 1e-3:
        raise SchemaValidationError(
            f"trim.lead_in_s ({lead_in}) + trim.lead_out_s ({lead_out}) exceeds duration_s ({duration_s})"
        )
    if "threshold_dbfs" in trim:
        _check_range(trim["threshold_dbfs"], "trim.threshold_dbfs", minimum=-120.0, maximum=-10.0)

    tempo = _check_keys(root["tempo"], "tempo", {"head", "tail"})
    _validate_tempo_section(tempo["head"], "tempo.head")
    _validate_tempo_section(tempo["tail"], "tempo.tail")

    beats = _check_keys(
        root["beats"], "beats", {"beats_per_bar", "head_downbeats_s", "tail_downbeats_s"}
    )
    _check_range(beats["beats_per_bar"], "beats.beats_per_bar", minimum=1, maximum=16, integer=True)
    for field in ("head_downbeats_s", "tail_downbeats_s"):
        arr = beats[field]
        if not isinstance(arr, list):
            raise SchemaValidationError(f"beats.{field} must be a list")
        prev = -1.0
        for idx, t in enumerate(arr):
            ft = _check_range(t, f"beats.{field}[{idx}]", minimum=0.0, maximum=duration_s + 1e-3)
            if ft < prev:
                raise SchemaValidationError(f"beats.{field} must be sorted ascending")
            prev = ft

    energy = _check_keys(root["energy"], "energy", {"hop_s", "head_rms_db", "tail_rms_db"})
    _check_range(energy["hop_s"], "energy.hop_s", exclusive_minimum=0.0)
    for field in ("head_rms_db", "tail_rms_db"):
        arr = energy[field]
        if not isinstance(arr, list):
            raise SchemaValidationError(f"energy.{field} must be a list")
        for idx, v in enumerate(arr):
            _check_range(v, f"energy.{field}[{idx}]", minimum=-120.0, maximum=12.0)

    bass = _check_keys(root["bass"], "bass", {"low_band_energy_ratio", "kick_dominant"})
    _check_range(
        bass["low_band_energy_ratio"], "bass.low_band_energy_ratio", minimum=0.0, maximum=1.0
    )
    if not isinstance(bass["kick_dominant"], bool):
        raise SchemaValidationError("bass.kick_dominant must be a boolean")

    intro = _check_keys(root["intro"], "intro", {"end_s", "kind"})
    _check_range(intro["end_s"], "intro.end_s", minimum=0.0, maximum=duration_s + 1e-3)
    if intro["kind"] not in VALID_INTRO_KINDS:
        raise SchemaValidationError(f"intro.kind invalid: {intro['kind']!r}")

    outro = _check_keys(root["outro"], "outro", {"start_s", "kind"})
    _check_range(outro["start_s"], "outro.start_s", minimum=0.0, maximum=duration_s + 1e-3)
    if outro["kind"] not in VALID_OUTRO_KINDS:
        raise SchemaValidationError(f"outro.kind invalid: {outro['kind']!r}")

    analysis = _check_keys(root["analysis"], "analysis", {"version", "method", "overall_confidence"})
    if not isinstance(analysis["version"], str) or not analysis["version"]:
        raise SchemaValidationError("analysis.version must be a non-empty string")
    if not isinstance(analysis["method"], str) or not analysis["method"]:
        raise SchemaValidationError("analysis.method must be a non-empty string")
    _check_range(
        analysis["overall_confidence"], "analysis.overall_confidence", minimum=0.0, maximum=1.0
    )

    if "gapless_group_id" in root:
        gid = root["gapless_group_id"]
        if gid is not None and not isinstance(gid, str):
            raise SchemaValidationError("gapless_group_id must be string or null")
    if "is_continuous_mix" in root and not isinstance(root["is_continuous_mix"], bool):
        raise SchemaValidationError("is_continuous_mix must be boolean")

    # Also verify against the committed JSON Schema via `jsonschema` when available.
    try:
        import jsonschema  # type: ignore[import-not-found]
    except ImportError:
        return

    resolved_path = schema_path or default_schema_path()
    if resolved_path.is_file():
        schema = load_committed_schema(resolved_path)
        validator = jsonschema.Draft202012Validator(schema)
        errors = sorted(validator.iter_errors(payload), key=lambda e: list(e.path))
        if errors:
            first = errors[0]
            raise SchemaValidationError(
                f"JSON Schema validation failed at {list(first.path)}: {first.message}"
            )
