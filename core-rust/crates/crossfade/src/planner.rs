//! Off-RT musical crossfade planner (R2): beat-matched, energy-aware trigger
//! selection, cost function, ±25% duration adaptation, optional bounded tempo ramp,
//! gapless/short-track skips, and deterministic fallbacks.
//!
//! # Guarantees
//! - Runs strictly off the audio thread; never blocks playback waiting for analysis.
//! - Missing hints immediately produce a valid [`PlannedBy::Default`] equal-power plan.
//! - User crossfade duration (`3..=12 s`) may adapt by up to `±25%` for musical
//!   alignment, strictly clamped to `3..=12 s` unless a track is too short (in which
//!   case it shrinks to fit and records `duration_shrunk_for_short_track = true`).
//! - Skips crossfading for gapless/continuous consecutive tracks and very short tracks.
//! - Preserves `OutroKind::Ring` reverb tails without hard truncation.

use crate::contracts::{
    compute_loudness_gain_db, CrossfadeSettings, CurveLaw, IntroKind, OutroKind, PlannedBy,
    TempoRampPlan, TempoSection, TransitionHints, TransitionPlan,
};
use crate::crossover::{select_low_band_policy, LowBandConfig};
use crate::tempo_ramp::{clamp_tempo_ramp, MAX_TEMPO_RAMP_DEVIATION};
use crate::{DEFAULT_TRUE_PEAK_CEILING_DBTP, MAX_CROSSFADE_S, MIN_CROSSFADE_S};

/// Default minimum local tempo confidence required on both tracks for beat alignment.
pub const DEFAULT_MIN_TEMPO_CONFIDENCE: f64 = 0.65;

/// Default maximum relative tempo difference (`±6%`) for beat alignment.
pub const DEFAULT_MAX_TEMPO_DELTA_RATIO: f64 = 0.06;

/// Maximum relative duration adaptation (`±25%` around user setting).
pub const MAX_DURATION_ADAPT_RATIO: f64 = 0.25;

/// Tracks shorter than this active duration (seconds) skip crossfading altogether.
pub const DEFAULT_MIN_TRACK_FOR_CROSSFADE_S: f64 = 5.0;

/// Maximum fraction of the shorter track that a shrunk crossfade may occupy (`40%`).
const MAX_SHORT_TRACK_OVERLAP_FRACTION: f64 = 0.40;

/// Minimum viable crossfade length in seconds when shrinking for short tracks.
const MIN_VIABLE_SHRUNK_CROSSFADE_S: f64 = 0.75;

/// Planner tuning knobs (all non-RT configuration).
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct PlannerConfig {
    /// Master toggle for beat-aligned trigger search (when hints are confident).
    pub enable_beat_alignment: bool,
    /// Optional bounded tempo ramp (`±6%`); **off by default** per R2.
    pub enable_tempo_ramp: bool,
    /// Minimum local tempo confidence on both A tail and B head to attempt beat matching.
    pub min_tempo_confidence: f64,
    /// Minimum confidence on secondary octave candidates when checking 0.5x/2x matches.
    pub min_octave_candidate_confidence: f64,
    /// Maximum fractional BPM difference `|bpm_in - bpm_out| / bpm_out` for beat alignment.
    pub max_tempo_delta_ratio: f64,
    /// Minimum active track duration (seconds) below which crossfade is skipped.
    pub min_track_duration_s: f64,
    /// Low-band policy selection configuration (passed into `select_low_band_policy`).
    pub low_band: LowBandConfig,
    /// True-peak ceiling in dBTP for pre-mix loudness matching.
    pub true_peak_ceiling_dbtp: f64,
    /// Cost weights.
    pub weights: PlannerCostWeights,
}

impl Default for PlannerConfig {
    fn default() -> Self {
        Self {
            enable_beat_alignment: true,
            enable_tempo_ramp: false,
            min_tempo_confidence: DEFAULT_MIN_TEMPO_CONFIDENCE,
            min_octave_candidate_confidence: 0.45,
            max_tempo_delta_ratio: DEFAULT_MAX_TEMPO_DELTA_RATIO,
            min_track_duration_s: DEFAULT_MIN_TRACK_FOR_CROSSFADE_S,
            low_band: LowBandConfig::default(),
            true_peak_ceiling_dbtp: DEFAULT_TRUE_PEAK_CEILING_DBTP,
            weights: PlannerCostWeights::default(),
        }
    }
}

/// Relative weights for the musical trigger cost function.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct PlannerCostWeights {
    pub beat_phase: f64,
    pub energy_match: f64,
    pub region_fit: f64,
    pub vocal_loud_overlap: f64,
    pub duration_deviation: f64,
}

impl Default for PlannerCostWeights {
    fn default() -> Self {
        Self {
            beat_phase: 3.5,
            energy_match: 2.0,
            region_fit: 1.5,
            vocal_loud_overlap: 2.5,
            duration_deviation: 0.8,
        }
    }
}

/// Why the planner skipped crossfading (if `plan.skip_crossfade == true`).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SkipReason {
    DisabledByUser,
    GaplessOrContinuousMix,
    TrackTooShort,
    InvalidStreamParameters,
}

/// Diagnostic telemetry explaining how a [`TransitionPlan`] was derived.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct PlanDiagnostics {
    pub skip_reason: Option<SkipReason>,
    /// True when both tracks satisfied tempo confidence & delta limits and downbeats were aligned.
    pub beat_aligned: bool,
    /// Beat-phase error in milliseconds at the primary alignment anchor (entry or bass-swap downbeat).
    pub anchor_phase_error_ms: Option<f64>,
    /// Effective outgoing local BPM used for planning (after any octave disambiguation).
    pub matched_bpm_out: Option<f64>,
    /// Effective incoming local BPM used for planning.
    pub matched_bpm_in: Option<f64>,
    /// True when track length forced shrinking below `MIN_CROSSFADE_S` or requested duration.
    pub duration_shrunk_for_short_track: bool,
    /// True when Track A's `OutroKind::Ring` tail was preserved (no trailing silence trim cut).
    pub ring_tail_preserved: bool,
    /// Number of candidate `(start_out, start_in, duration)` tuples scored.
    pub candidates_evaluated: usize,
    /// Winning total cost value (lower is better).
    pub winning_cost: f64,
}

impl Default for PlanDiagnostics {
    fn default() -> Self {
        Self {
            skip_reason: None,
            beat_aligned: false,
            anchor_phase_error_ms: None,
            matched_bpm_out: None,
            matched_bpm_in: None,
            duration_shrunk_for_short_track: false,
            ring_tail_preserved: false,
            candidates_evaluated: 0,
            winning_cost: 0.0,
        }
    }
}

/// Combined planner output: the RT-ready [`TransitionPlan`] plus off-RT diagnostics.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct PlanOutcome {
    pub plan: TransitionPlan,
    pub diagnostics: PlanDiagnostics,
}

/// Track-level metadata known to the playback engine even before Python hints arrive.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct TrackFrameInfo {
    pub total_frames: u64,
    pub sample_rate_hz: u32,
    pub channels: usize,
    /// Optional metadata flag for gapless/continuous album playback even without Python hints.
    pub is_continuous_mix: bool,
}

/// Input bundle for [`plan_transition`].
#[derive(Debug, Clone, Copy)]
pub struct PlanRequest<'a> {
    pub plan_id: u64,
    pub out_track: TrackFrameInfo,
    pub in_track: TrackFrameInfo,
    pub hints_out: Option<&'a TransitionHints>,
    pub hints_in: Option<&'a TransitionHints>,
    pub settings: CrossfadeSettings,
    pub config: PlannerConfig,
}

/// Computes an optimal, real-time-safe [`TransitionPlan`] off the audio thread.
///
/// Never blocks waiting for analysis: if hints are missing, immediately returns a
/// loudness-safe equal-power [`PlannedBy::Default`] plan.
pub fn plan_transition(req: PlanRequest<'_>) -> PlanOutcome {
    let sr = req.out_track.sample_rate_hz;
    if sr == 0 || req.in_track.sample_rate_hz == 0 || req.out_track.total_frames == 0 || req.in_track.total_frames == 0 {
        return skip_outcome(
            req.plan_id,
            req.out_track.total_frames,
            0,
            req.settings,
            0.0,
            0.0,
            PlannedBy::Default,
            SkipReason::InvalidStreamParameters,
        );
    }

    let gain_out_db = req.hints_out.map_or(0.0, |h| {
        compute_loudness_gain_db(
            h.loudness.integrated_lufs,
            h.loudness.true_peak_dbtp,
            req.settings.target_lufs,
            req.config.true_peak_ceiling_dbtp,
        )
    });
    let gain_in_db = req.hints_in.map_or(0.0, |h| {
        compute_loudness_gain_db(
            h.loudness.integrated_lufs,
            h.loudness.true_peak_dbtp,
            req.settings.target_lufs,
            req.config.true_peak_ceiling_dbtp,
        )
    });

    if !req.settings.enabled {
        return skip_outcome(
            req.plan_id,
            req.out_track.total_frames,
            0,
            req.settings,
            gain_out_db,
            gain_in_db,
            if req.hints_out.is_some() || req.hints_in.is_some() {
                PlannedBy::Hints
            } else {
                PlannedBy::Default
            },
            SkipReason::DisabledByUser,
        );
    }

    // Skip crossfading for gapless / continuous consecutive tracks (never trim silence).
    if is_gapless_pair(req.out_track, req.in_track, req.hints_out, req.hints_in) {
        return skip_outcome(
            req.plan_id,
            req.out_track.total_frames,
            0,
            req.settings,
            gain_out_db,
            gain_in_db,
            if req.hints_out.is_some() || req.hints_in.is_some() {
                PlannedBy::Hints
            } else {
                PlannedBy::Default
            },
            SkipReason::GaplessOrContinuousMix,
        );
    }

    let sr_f = f64::from(sr);
    let out_dur_s = (req.out_track.total_frames as f64) / sr_f;
    let in_dur_s = (req.in_track.total_frames as f64) / sr_f;

    // Preserve reverb ring-out tails on outgoing track A (R4): do not trim trailing tail when Ring.
    let ring_tail_preserved = req
        .hints_out
        .is_some_and(|h| h.outro.kind == OutroKind::Ring);
    let out_trim_tail_s = if ring_tail_preserved {
        0.0
    } else {
        req.hints_out
            .map_or(0.0, |h| h.trim.lead_out_s.clamp(0.0, out_dur_s * 0.5))
    };
    let in_trim_head_s = req
        .hints_in
        .map_or(0.0, |h| h.trim.lead_in_s.clamp(0.0, in_dur_s * 0.5));
    let out_trim_head_s = req
        .hints_out
        .map_or(0.0, |h| h.trim.lead_in_s.clamp(0.0, out_dur_s * 0.5));
    let in_trim_tail_s = req
        .hints_in
        .map_or(0.0, |h| h.trim.lead_out_s.clamp(0.0, in_dur_s * 0.5));

    let active_out_end_s = (out_dur_s - out_trim_tail_s).max(0.0);
    let active_out_dur_s = (active_out_end_s - out_trim_head_s).max(0.0);
    let active_in_dur_s = (in_dur_s - in_trim_head_s - in_trim_tail_s).max(0.0);
    let shorter_active_s = active_out_dur_s.min(active_in_dur_s);

    // Very short tracks skip crossfading cleanly.
    let max_safe_overlap_s = shorter_active_s * MAX_SHORT_TRACK_OVERLAP_FRACTION;
    if shorter_active_s < req.config.min_track_duration_s
        || max_safe_overlap_s < MIN_VIABLE_SHRUNK_CROSSFADE_S
    {
        let start_out_frames = secs_to_frames(active_out_end_s, sr).min(req.out_track.total_frames);
        let start_in_frames = secs_to_frames(in_trim_head_s, sr).min(req.in_track.total_frames);
        return skip_outcome(
            req.plan_id,
            start_out_frames,
            start_in_frames,
            req.settings,
            gain_out_db,
            gain_in_db,
            if req.hints_out.is_some() || req.hints_in.is_some() {
                PlannedBy::Hints
            } else {
                PlannedBy::Default
            },
            SkipReason::TrackTooShort,
        );
    }

    // Missing hints on either track -> immediate default equal-power fallback (never block).
    let (Some(hints_out), Some(hints_in)) = (req.hints_out, req.hints_in) else {
        let out_trim_tail_frames = secs_to_frames(out_trim_tail_s, sr);
        let in_trim_head_frames = secs_to_frames(in_trim_head_s, sr);
        let mut plan = TransitionPlan::default_fallback(
            req.plan_id,
            sr,
            req.out_track.total_frames,
            req.in_track.total_frames,
            out_trim_tail_frames,
            in_trim_head_frames,
            req.settings,
            gain_out_db,
            gain_in_db,
        );
        let requested_s = req.settings.clamped_duration_s();
        let actual_s = (plan.len_frames as f64) / sr_f;
        let shrunk = !plan.skip_crossfade && actual_s + 0.05 < requested_s;
        // Select low-band policy safely even on partial hints (defaults to FullBand when None).
        plan.low_policy = select_low_band_policy(
            req.config.low_band,
            req.hints_out,
            req.hints_in,
            plan.len_frames,
            sr,
            req.out_track.channels,
            None,
        );
        return PlanOutcome {
            plan,
            diagnostics: PlanDiagnostics {
                skip_reason: if plan.skip_crossfade {
                    Some(SkipReason::TrackTooShort)
                } else {
                    None
                },
                duration_shrunk_for_short_track: shrunk,
                ring_tail_preserved,
                ..PlanDiagnostics::default()
            },
        };
    };

    // Determine curve law (user override > repeat-one EqualGain > default EqualPower).
    let curve = req.settings.curve_override.unwrap_or_else(|| {
        if hints_out.content_id == hints_in.content_id {
            CurveLaw::EqualGain
        } else {
            CurveLaw::EqualPower
        }
    });

    // Compute allowed crossfade duration bounds: ±25% clamped to [3, 12] s,
    // or shrunk cleanly if either track is too short.
    let user_dur_s = req.settings.clamped_duration_s();
    let (dur_min_s, dur_max_s, nominal_dur_s, duration_shrunk) = if max_safe_overlap_s < user_dur_s {
        let shrunk = max_safe_overlap_s.max(MIN_VIABLE_SHRUNK_CROSSFADE_S);
        let lo = (shrunk * 0.80).max(MIN_VIABLE_SHRUNK_CROSSFADE_S);
        (lo, shrunk, shrunk, true)
    } else {
        let lo = (user_dur_s * (1.0 - MAX_DURATION_ADAPT_RATIO)).clamp(MIN_CROSSFADE_S, MAX_CROSSFADE_S);
        let hi = (user_dur_s * (1.0 + MAX_DURATION_ADAPT_RATIO))
            .min(max_safe_overlap_s)
            .clamp(lo, MAX_CROSSFADE_S);
        (lo, hi, user_dur_s.clamp(lo, hi), false)
    };

    // Check whether beat alignment is eligible (high confidence + small tempo delta).
    let tempo_match = if req.config.enable_beat_alignment {
        resolve_compatible_tempos(&hints_out.tempo.tail, &hints_in.tempo.head, req.config)
    } else {
        None
    };

    let can_beat_align = tempo_match.is_some()
        && !hints_out.beats.tail_downbeats_s.is_empty()
        && !hints_in.beats.head_downbeats_s.is_empty();

    let nominal_out_s = (active_out_end_s - nominal_dur_s).max(out_trim_head_s);
    let search_half_window_s = (0.5 * nominal_dur_s).max(4.0);
    let out_search_lo_s = (nominal_out_s - search_half_window_s).max(out_trim_head_s);
    let out_search_hi_s = (active_out_end_s - dur_min_s).max(out_search_lo_s);

    let dur_candidates = build_duration_candidates(dur_min_s, nominal_dur_s, dur_max_s);
    let eval_ctx = CostContext {
        hints_out,
        hints_in,
        out_dur_s,
        active_out_end_s,
        in_trim_head_s,
        nominal_out_s,
        nominal_dur_s,
        weights: req.config.weights,
    };

    let mut best_cand: Option<ScoredCandidate> = None;
    let mut candidates_evaluated: usize = 0;

    if let Some(tm) = tempo_match.filter(|_| can_beat_align) {
        let beat_a_s = 60.0 / tm.bpm_out;
        let max_in_anchor_s = (in_trim_head_s + hints_in.intro.end_s.max(8.0) + nominal_dur_s)
            .min(in_dur_s - in_trim_tail_s - dur_min_s)
            .max(in_trim_head_s);

        // Evaluate candidate downbeat pairs (db_A, db_B) as both:
        // (a) entry-aligned at p = 0 (`start_out = db_A`, `start_in = db_B`), and
        // (b) midpoint/bass-swap-aligned (`start_out = db_A - swap`, `start_in = db_B - swap`)
        //     when `db_B` lies sufficiently past `in_trim_head_s`.
        for &db_a in &hints_out.beats.tail_downbeats_s {
            if !db_a.is_finite() {
                continue;
            }
            for &db_b in &hints_in.beats.head_downbeats_s {
                if !db_b.is_finite() || db_b < in_trim_head_s - 0.05 || db_b > max_in_anchor_s {
                    continue;
                }
                for &dur_s in &dur_candidates {
                    // Option (a): Align downbeats at transition start (p = 0) and place bass-swap
                    // at the closest aligned bar/beat near the transition midpoint.
                    if db_a >= out_search_lo_s && db_a <= out_search_hi_s {
                        let start_out_s = db_a;
                        let start_in_s = db_b.max(in_trim_head_s);
                        if start_out_s + dur_s <= out_dur_s
                            && start_in_s + dur_s <= in_dur_s - in_trim_tail_s
                        {
                            let swap_offset_s = choose_swap_offset_s(
                                dur_s,
                                beat_a_s,
                                hints_out.beats.beats_per_bar,
                            );
                            let anchor_err_s = (start_in_s - db_b).abs();
                            let cost = score_candidate(
                                &eval_ctx,
                                start_out_s,
                                start_in_s,
                                dur_s,
                                Some((anchor_err_s, beat_a_s)),
                            );
                            candidates_evaluated = candidates_evaluated.saturating_add(1);
                            update_best(
                                &mut best_cand,
                                ScoredCandidate {
                                    start_out_s,
                                    start_in_s,
                                    dur_s,
                                    swap_offset_s: Some(swap_offset_s),
                                    anchor_phase_error_ms: Some(anchor_err_s * 1000.0),
                                    beat_aligned: true,
                                    cost,
                                },
                            );
                        }
                    }

                    // Option (b): Align downbeats at the midpoint bass-swap anchor so A & B
                    // lock phase right where both tracks are loudest (`p ~= 0.5`).
                    let desired_swap_s = (0.5 * dur_s).clamp(beat_a_s, (dur_s - beat_a_s).max(beat_a_s));
                    if db_b >= in_trim_head_s + desired_swap_s && db_a >= out_search_lo_s + desired_swap_s {
                        let start_out_s = db_a - desired_swap_s;
                        let start_in_s = db_b - desired_swap_s;
                        if start_out_s >= out_search_lo_s
                            && start_out_s <= out_search_hi_s
                            && start_out_s + dur_s <= out_dur_s
                            && start_in_s >= in_trim_head_s
                            && start_in_s + dur_s <= in_dur_s - in_trim_tail_s
                        {
                            // At `swap_offset_s = desired_swap_s`, both tracks hit their downbeat
                            // on the exact same frame (`anchor_err_s == 0.0` before quantization).
                            let anchor_err_s = ((start_out_s + desired_swap_s - db_a)
                                - (start_in_s + desired_swap_s - db_b))
                                .abs();
                            let cost = score_candidate(
                                &eval_ctx,
                                start_out_s,
                                start_in_s,
                                dur_s,
                                Some((anchor_err_s, beat_a_s)),
                            );
                            candidates_evaluated = candidates_evaluated.saturating_add(1);
                            update_best(
                                &mut best_cand,
                                ScoredCandidate {
                                    start_out_s,
                                    start_in_s,
                                    dur_s,
                                    swap_offset_s: Some(desired_swap_s),
                                    anchor_phase_error_ms: Some(anchor_err_s * 1000.0),
                                    beat_aligned: true,
                                    cost,
                                },
                            );
                        }
                    }
                }
            }
        }
    }

    // Energy-aware fallback search (when beat alignment is disabled, ineligible, or no downbeats fell in window).
    if best_cand.is_none() {
        let step_s = 0.25_f64;
        let span_s = (out_search_hi_s - out_search_lo_s).max(0.0);
        let n_steps = ((span_s / step_s).floor() as usize).min(120);
        let start_in_s = in_trim_head_s;

        for step_idx in 0..=n_steps {
            let start_out_s = (out_search_lo_s + (step_idx as f64) * step_s).min(out_search_hi_s);
            for &dur_s in &dur_candidates {
                if start_out_s + dur_s > out_dur_s {
                    continue;
                }
                if start_in_s + dur_s > in_dur_s - in_trim_tail_s {
                    continue;
                }
                let cost = score_candidate(&eval_ctx, start_out_s, start_in_s, dur_s, None);
                candidates_evaluated = candidates_evaluated.saturating_add(1);
                update_best(
                    &mut best_cand,
                    ScoredCandidate {
                        start_out_s,
                        start_in_s,
                        dur_s,
                        swap_offset_s: None,
                        anchor_phase_error_ms: None,
                        beat_aligned: false,
                        cost,
                    },
                );
            }
        }
    }

    let winner = best_cand.unwrap_or(ScoredCandidate {
        start_out_s: nominal_out_s,
        start_in_s: in_trim_head_s,
        dur_s: nominal_dur_s,
        swap_offset_s: None,
        anchor_phase_error_ms: None,
        beat_aligned: false,
        cost: 0.0,
    });

    // Convert winning seconds to exact sample frames, clamping safely inside track bounds.
    let len_frames = secs_to_frames(winner.dur_s, sr).max(1);
    let max_start_out = req.out_track.total_frames.saturating_sub(len_frames);
    let start_frame_out = secs_to_frames(winner.start_out_s, sr).min(max_start_out);
    let max_start_in = req.in_track.total_frames.saturating_sub(len_frames);
    let start_frame_in = secs_to_frames(winner.start_in_s, sr).min(max_start_in);

    // Recompute actual post-quantization anchor beat-phase error in ms when beat aligned.
    let quantized_phase_err_ms = if winner.beat_aligned {
        let q_out_s = (start_frame_out as f64) / sr_f;
        let q_in_s = (start_frame_in as f64) / sr_f;
        let err_s = ((q_out_s - winner.start_out_s) - (q_in_s - winner.start_in_s)).abs()
            + winner.anchor_phase_error_ms.unwrap_or(0.0) / 1000.0;
        Some(err_s * 1000.0)
    } else {
        None
    };

    let swap_offset_frames = winner
        .swap_offset_s
        .map(|s| secs_to_frames(s, sr).clamp(1, len_frames.saturating_sub(1).max(1)));

    let low_policy = select_low_band_policy(
        req.config.low_band,
        Some(hints_out),
        Some(hints_in),
        len_frames,
        sr,
        req.out_track.channels,
        swap_offset_frames,
    );

    // Optional bounded tempo ramp (±6%, off by default): ramp incoming track B from
    // outgoing track A's BPM (`bpm_out / bpm_in`) smoothly back to `1.0` across the overlap.
    let tempo_ramp = if req.config.enable_tempo_ramp && winner.beat_aligned {
        tempo_match.and_then(|tm| {
            let ratio = (tm.bpm_out / tm.bpm_in) as f32;
            let dev = (ratio - 1.0).abs();
            if dev >= 0.002 && dev <= MAX_TEMPO_RAMP_DEVIATION {
                Some(clamp_tempo_ramp(TempoRampPlan {
                    start_ratio: ratio,
                    end_ratio: 1.0,
                    max_deviation_ratio: MAX_TEMPO_RAMP_DEVIATION,
                }))
            } else {
                None
            }
        })
    } else {
        None
    };

    let plan = TransitionPlan {
        plan_id: req.plan_id,
        start_frame_out,
        start_frame_in,
        len_frames,
        curve,
        low_policy,
        tempo_ramp,
        gain_out_db,
        gain_in_db,
        planned_by: PlannedBy::Hints,
        skip_crossfade: false,
    };

    PlanOutcome {
        plan,
        diagnostics: PlanDiagnostics {
            skip_reason: None,
            beat_aligned: winner.beat_aligned,
            anchor_phase_error_ms: quantized_phase_err_ms,
            matched_bpm_out: tempo_match.map(|t| t.bpm_out),
            matched_bpm_in: tempo_match.map(|t| t.bpm_in),
            duration_shrunk_for_short_track: duration_shrunk,
            ring_tail_preserved,
            candidates_evaluated,
            winning_cost: winner.cost,
        },
    }
}

#[derive(Debug, Clone, Copy)]
struct TempoMatch {
    bpm_out: f64,
    bpm_in: f64,
}

#[derive(Debug, Clone, Copy)]
struct ScoredCandidate {
    start_out_s: f64,
    start_in_s: f64,
    dur_s: f64,
    swap_offset_s: Option<f64>,
    anchor_phase_error_ms: Option<f64>,
    beat_aligned: bool,
    cost: f64,
}

struct CostContext<'a> {
    hints_out: &'a TransitionHints,
    hints_in: &'a TransitionHints,
    out_dur_s: f64,
    active_out_end_s: f64,
    in_trim_head_s: f64,
    nominal_out_s: f64,
    nominal_dur_s: f64,
    weights: PlannerCostWeights,
}

fn is_gapless_pair(
    out_track: TrackFrameInfo,
    in_track: TrackFrameInfo,
    hints_out: Option<&TransitionHints>,
    hints_in: Option<&TransitionHints>,
) -> bool {
    if out_track.is_continuous_mix || in_track.is_continuous_mix {
        return true;
    }
    if hints_out.is_some_and(|h| h.is_continuous_mix)
        || hints_in.is_some_and(|h| h.is_continuous_mix)
    {
        return true;
    }
    if let (Some(a), Some(b)) = (hints_out, hints_in) {
        if let (Some(ga), Some(gb)) = (&a.gapless_group_id, &b.gapless_group_id) {
            if !ga.trim().is_empty() && ga == gb {
                return true;
            }
        }
    }
    false
}

/// Checks whether outgoing tail and incoming head tempos are confident and within
/// `max_tempo_delta_ratio`, also testing reliable octave candidates when needed.
fn resolve_compatible_tempos(
    tail: &TempoSection,
    head: &TempoSection,
    config: PlannerConfig,
) -> Option<TempoMatch> {
    if !tail.confidence.is_finite()
        || !head.confidence.is_finite()
        || tail.confidence < config.min_tempo_confidence
        || head.confidence < config.min_tempo_confidence
    {
        return None;
    }

    let max_delta = config.max_tempo_delta_ratio.clamp(0.0, 0.15);

    // 1. Primary BPM comparison.
    if tail.bpm.is_finite() && head.bpm.is_finite() && tail.bpm > 20.0 && head.bpm > 20.0 {
        let rel = (head.bpm - tail.bpm).abs() / tail.bpm;
        if rel <= max_delta {
            return Some(TempoMatch {
                bpm_out: tail.bpm,
                bpm_in: head.bpm,
            });
        }
    }

    // 2. Fallback to confident octave candidates (handles 0.5x / 2x ambiguity reported by Python).
    let mut best: Option<(f64, TempoMatch)> = None;
    let out_cands = tail
        .candidates
        .iter()
        .filter(|c| c.bpm.is_finite() && c.bpm > 20.0 && c.confidence >= config.min_octave_candidate_confidence);
    for co in out_cands {
        let in_cands = head
            .candidates
            .iter()
            .filter(|c| c.bpm.is_finite() && c.bpm > 20.0 && c.confidence >= config.min_octave_candidate_confidence);
        for ci in in_cands {
            let rel = (ci.bpm - co.bpm).abs() / co.bpm;
            if rel <= max_delta {
                let score = rel - 0.05 * (co.confidence + ci.confidence);
                if best.is_none_or(|(b_score, _)| score < b_score) {
                    best = Some((
                        score,
                        TempoMatch {
                            bpm_out: co.bpm,
                            bpm_in: ci.bpm,
                        },
                    ));
                }
            }
        }
    }

    best.map(|(_, tm)| tm)
}

fn build_duration_candidates(min_s: f64, nominal_s: f64, max_s: f64) -> [f64; 5] {
    let mid_lo = 0.5 * (min_s + nominal_s);
    let mid_hi = 0.5 * (nominal_s + max_s);
    [min_s, mid_lo, nominal_s, mid_hi, max_s]
}

fn choose_swap_offset_s(dur_s: f64, beat_s: f64, beats_per_bar: u8) -> f64 {
    let bar_s = (beat_s * f64::from(beats_per_bar.max(1))).max(0.25);
    let target = 0.5 * dur_s;
    let n_bars = (target / bar_s).round().max(1.0);
    let snapped = n_bars * bar_s;
    if snapped >= beat_s && snapped <= dur_s - beat_s {
        snapped
    } else {
        target.clamp(beat_s.min(dur_s * 0.5), (dur_s - beat_s).max(dur_s * 0.5))
    }
}

fn score_candidate(
    ctx: &CostContext<'_>,
    start_out_s: f64,
    start_in_s: f64,
    dur_s: f64,
    beat_info: Option<(f64, f64)>,
) -> f64 {
    // 1. Beat-phase error term.
    let c_phase = match beat_info {
        Some((err_s, beat_s)) if beat_s > 0.05 => (err_s / (0.5 * beat_s)).min(2.0),
        _ => 0.0,
    };

    // 2. Energy match term: prefer A's declining outro and B's lower-energy intro.
    let (out_mean_db, out_slope_db_s, out_body_db) = tail_energy_stats(ctx.hints_out, start_out_s, dur_s);
    let (in_mean_db, _, in_body_db) = head_energy_stats(ctx.hints_in, start_in_s, dur_s);

    // Reward negative slope (declining A); penalize flat/rising A.
    let out_decline_cost = ((out_slope_db_s + 1.5) / 4.0).clamp(0.0, 1.5);
    // Reward B starting quieter than its full body; penalize slamming straight into peak body.
    let in_headroom_db = (in_body_db - in_mean_db).clamp(0.0, 18.0);
    let in_intro_cost = (1.0 - in_headroom_db / 12.0).clamp(0.0, 1.0);
    // Penalize excessive simultaneous loud energy during overlap.
    let out_rel_db = (out_mean_db - out_body_db).clamp(-30.0, 0.0);
    let overlap_loudness_cost = ((out_rel_db + 10.0) / 10.0).clamp(0.0, 1.0) * in_intro_cost;
    let c_energy = 0.40 * out_decline_cost + 0.35 * in_intro_cost + 0.25 * overlap_loudness_cost;

    // 3. Outro / intro region fit.
    let outro_dist = (start_out_s - ctx.hints_out.outro.start_s).abs();
    let outro_fit = (outro_dist / ctx.nominal_dur_s.max(1.0)).min(1.5);

    let intro_target_end = ctx.hints_in.intro.end_s.max(ctx.in_trim_head_s);
    let fade_end_in = start_in_s + dur_s;
    let intro_fit = if ctx.hints_in.intro.end_s > ctx.in_trim_head_s + 1.0 {
        ((fade_end_in - intro_target_end).abs() / ctx.nominal_dur_s.max(1.0)).min(1.5)
    } else {
        ((start_in_s - ctx.in_trim_head_s).abs() / ctx.nominal_dur_s.max(1.0)).min(1.0)
    };

    // For Ring outros, avoid ending the fade prematurely before the reverb decays.
    let ring_cut_penalty = if ctx.hints_out.outro.kind == OutroKind::Ring {
        let unused_ring_s = (ctx.out_dur_s - (start_out_s + dur_s)).max(0.0);
        (unused_ring_s / ctx.nominal_dur_s.max(1.0)).min(1.0)
    } else {
        0.0
    };
    let c_region = 0.45 * outro_fit + 0.45 * intro_fit + 0.35 * ring_cut_penalty;

    // 4. Vocal / loud section overlap penalty.
    let a_still_loud = ((out_mean_db - (out_body_db - 6.0)) / 6.0).clamp(0.0, 1.0);
    let b_vocal_or_full = match ctx.hints_in.intro.kind {
        IntroKind::Vocal => 1.0,
        IntroKind::Full => 0.75,
        IntroKind::Instrumental => 0.25,
        IntroKind::Sparse | IntroKind::Silence => 0.0,
    };
    // Longer overlap amplifies clash when A is still loud and B enters with vocals/full mix.
    let dur_scale = (dur_s / ctx.nominal_dur_s.max(1.0)).clamp(0.75, 1.25);
    let hard_outro_boost = if ctx.hints_out.outro.kind == OutroKind::Hard {
        0.35 * dur_scale
    } else {
        0.0
    };
    let c_vocal = a_still_loud * b_vocal_or_full * dur_scale + hard_outro_boost * b_vocal_or_full;

    // 5. Soft duration & nominal-position preference (deterministic tie-breaker).
    let dur_norm = ((dur_s - ctx.nominal_dur_s) / (0.25 * ctx.nominal_dur_s.max(1.0))).abs();
    let pos_norm = ((start_out_s - ctx.nominal_out_s) / ctx.nominal_dur_s.max(1.0)).abs();
    // Slight penalty for running past active_out_end_s (unless Ring).
    let overrun_s = if ctx.hints_out.outro.kind == OutroKind::Ring {
        0.0
    } else {
        ((start_out_s + dur_s) - ctx.active_out_end_s).max(0.0)
    };
    let c_dur = 0.5 * dur_norm * dur_norm + 0.25 * pos_norm + 0.5 * overrun_s;

    ctx.weights.beat_phase * c_phase
        + ctx.weights.energy_match * c_energy
        + ctx.weights.region_fit * c_region
        + ctx.weights.vocal_loud_overlap * c_vocal
        + ctx.weights.duration_deviation * c_dur
}

fn tail_energy_stats(hints: &TransitionHints, start_s: f64, dur_s: f64) -> (f64, f64, f64) {
    let env = &hints.energy.tail_rms_db;
    let hop_s = hints.energy.hop_s.max(0.01);
    if env.is_empty() {
        return (-18.0, -1.0, -14.0);
    }
    let tail_span_s = (env.len() as f64) * hop_s;
    let active_end_s = (hints.duration_s - hints.trim.lead_out_s).max(0.0);
    let tail_start_s = (active_end_s - tail_span_s).max(0.0);
    window_energy_stats(env, hop_s, start_s - tail_start_s, dur_s)
}

fn head_energy_stats(hints: &TransitionHints, start_s: f64, dur_s: f64) -> (f64, f64, f64) {
    let env = &hints.energy.head_rms_db;
    let hop_s = hints.energy.hop_s.max(0.01);
    if env.is_empty() {
        return (-18.0, 1.0, -14.0);
    }
    window_energy_stats(env, hop_s, start_s - hints.trim.lead_in_s, dur_s)
}

/// Returns `(mean_db_in_window, slope_db_per_s, body_p80_db)` from an RMS envelope slice.
fn window_energy_stats(env: &[f64], hop_s: f64, rel_start_s: f64, dur_s: f64) -> (f64, f64, f64) {
    let n = env.len();
    if n == 0 {
        return (-18.0, 0.0, -14.0);
    }

    // Approximate 80th percentile body level without heap allocation on hot loops.
    let mut max_db = f64::NEG_INFINITY;
    let mut sum_all = 0.0_f64;
    for &v in env {
        let vf = if v.is_finite() { v } else { -60.0 };
        if vf > max_db {
            max_db = vf;
        }
        sum_all += vf;
    }
    let mean_all = sum_all / (n as f64);
    let body_db = 0.65 * max_db + 0.35 * mean_all;

    let i0 = ((rel_start_s / hop_s).floor().max(0.0) as usize).min(n.saturating_sub(1));
    let i1 = (((rel_start_s + dur_s) / hop_s).ceil().max(1.0) as usize).clamp(i0 + 1, n);

    let Some(slice) = env.get(i0..i1) else {
        return (body_db, 0.0, body_db);
    };
    let m = slice.len();
    if m == 0 {
        return (body_db, 0.0, body_db);
    }
    let mut sum = 0.0_f64;
    for &v in slice {
        sum += if v.is_finite() { v } else { -60.0 };
    }
    let mean_win = sum / (m as f64);

    let first_v = slice.first().copied().filter(|v| v.is_finite()).unwrap_or(mean_win);
    let last_v = slice.last().copied().filter(|v| v.is_finite()).unwrap_or(mean_win);
    let span = ((m.saturating_sub(1)) as f64 * hop_s).max(hop_s);
    let slope = (last_v - first_v) / span;

    (mean_win, slope, body_db)
}

fn update_best(best: &mut Option<ScoredCandidate>, cand: ScoredCandidate) {
    if best.is_none_or(|b| cand.cost < b.cost) {
        *best = Some(cand);
    }
}

#[inline]
fn secs_to_frames(secs: f64, sample_rate_hz: u32) -> u64 {
    if !secs.is_finite() || secs <= 0.0 {
        return 0;
    }
    (secs * f64::from(sample_rate_hz)).round().max(0.0) as u64
}

#[allow(clippy::too_many_arguments)]
fn skip_outcome(
    plan_id: u64,
    start_frame_out: u64,
    start_frame_in: u64,
    settings: CrossfadeSettings,
    gain_out_db: f32,
    gain_in_db: f32,
    planned_by: PlannedBy,
    reason: SkipReason,
) -> PlanOutcome {
    PlanOutcome {
        plan: TransitionPlan {
            plan_id,
            start_frame_out,
            start_frame_in,
            len_frames: 0,
            curve: settings.curve_override.unwrap_or(CurveLaw::EqualPower),
            low_policy: crate::contracts::LowBandPolicy::FullBand,
            tempo_ramp: None,
            gain_out_db,
            gain_in_db,
            planned_by,
            skip_crossfade: true,
        },
        diagnostics: PlanDiagnostics {
            skip_reason: Some(reason),
            ..PlanDiagnostics::default()
        },
    }
}
