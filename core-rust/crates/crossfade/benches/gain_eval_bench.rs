//! Criterion benchmarks comparing:
//! 1. Gain evaluation strategies: Phasor recurrence vs 2048-LUT vs Per-block ramp vs Exact f64
//! 2. Full `CrossfadeMixer::process_planar` throughput at 48 kHz for stereo (2 ch)
//!    and 7.1.4 (12 ch) across callback burst sizes 96, 256, and 512 frames.

use cadence_crossfade::{
    eval_curve_exact_f64, BlockRampGainEvaluator, CrossfadeMixer, CurveLaw, IncomingSlice,
    LimiterConfig, LimiterMode, LowBandPolicy, LutGainEvaluator, MixerConfig, PhasorGainEvaluator,
    PlanarView, PlanarViewMut, PlannedBy, TransitionPlan,
};
use criterion::{black_box, criterion_group, criterion_main, BenchmarkId, Criterion, Throughput};

fn bench_gain_evaluators(c: &mut Criterion) {
    let total_frames = 48_000_u64 * 6; // 6 s fade @ 48 kHz
    let block_frames = 256_usize;
    let lut = LutGainEvaluator::new();

    let mut group = c.benchmark_group("gain_evaluator_256_frames");
    group.throughput(Throughput::Elements(block_frames as u64));

    group.bench_function("phasor_f64_recurrence", |b| {
        let mut eval = PhasorGainEvaluator::new(CurveLaw::EqualPower, total_frames);
        b.iter(|| {
            if eval.is_finished() {
                eval.reset(CurveLaw::EqualPower, total_frames);
            }
            let mut acc = 0.0_f32;
            for _ in 0..block_frames {
                let g = eval.next_pair();
                acc += g.out + g.in_;
            }
            black_box(acc)
        });
    });

    group.bench_function("lut_2048_linear_interp", |b| {
        let inv_denom = 1.0 / ((total_frames - 1) as f64);
        let mut cursor = 0_u64;
        b.iter(|| {
            let mut acc = 0.0_f32;
            for _ in 0..block_frames {
                let p = (cursor as f64) * inv_denom;
                let g = lut.eval(CurveLaw::EqualPower, p);
                acc += g.out + g.in_;
                cursor = (cursor + 1) % total_frames;
            }
            black_box(acc)
        });
    });

    group.bench_function("block_ramp_linear", |b| {
        let mut cursor = 0_u64;
        b.iter(|| {
            let mut eval = BlockRampGainEvaluator::for_block(
                CurveLaw::EqualPower,
                cursor,
                block_frames,
                total_frames,
            );
            let mut acc = 0.0_f32;
            for _ in 0..block_frames {
                let g = eval.next_pair();
                acc += g.out + g.in_;
            }
            cursor = (cursor + block_frames as u64) % total_frames;
            black_box(acc)
        });
    });

    group.bench_function("exact_f64_cos_sin", |b| {
        let inv_denom = 1.0 / ((total_frames - 1) as f64);
        let mut cursor = 0_u64;
        b.iter(|| {
            let mut acc = 0.0_f64;
            for _ in 0..block_frames {
                let p = (cursor as f64) * inv_denom;
                let (go, gi) = eval_curve_exact_f64(CurveLaw::EqualPower, p);
                acc += go + gi;
                cursor = (cursor + 1) % total_frames;
            }
            black_box(acc)
        });
    });

    group.finish();
}

fn bench_planar_mixer(c: &mut Criterion) {
    let sr = 48_000_u32;
    let fade_frames = 48_000_u64 * 12;

    for &(layout_name, channels) in &[("stereo_2ch", 2usize), ("bed_7_1_4_12ch", 12usize)] {
        let mut group = c.benchmark_group(format!("crossfade_mixer_48khz_{layout_name}"));
        for &block in &[96usize, 256, 512] {
            group.throughput(Throughput::Elements(block as u64));
            group.bench_with_input(BenchmarkId::from_parameter(block), &block, |b, &n| {
                let mut mixer = CrossfadeMixer::new(MixerConfig {
                    sample_rate_hz: sr,
                    channels,
                    limiter: LimiterConfig {
                        enabled: true,
                        mode: LimiterMode::SoftZeroLatency,
                        ..LimiterConfig::default()
                    },
                    lfe_channel_index: if channels == 12 { Some(3) } else { None },
                })
                .expect("mixer init");
                let plan = TransitionPlan {
                    plan_id: 1,
                    start_frame_out: 0,
                    start_frame_in: 0,
                    len_frames: fade_frames,
                    curve: CurveLaw::EqualPower,
                    low_policy: LowBandPolicy::FullBand,
                    tempo_ramp: None,
                    gain_out_db: -1.5,
                    gain_in_db: -1.5,
                    planned_by: PlannedBy::Hints,
                    skip_crossfade: false,
                };
                mixer.arm_plan(plan);

                let a_bufs: Vec<Vec<f32>> = (0..channels).map(|_| vec![0.35_f32; n]).collect();
                let b_bufs: Vec<Vec<f32>> = (0..channels).map(|_| vec![0.30_f32; n]).collect();
                let mut o_bufs: Vec<Vec<f32>> = (0..channels).map(|_| vec![0.0_f32; n]).collect();
                let a_refs: Vec<&[f32]> = a_bufs.iter().map(|v| v.as_slice()).collect();
                let b_refs: Vec<&[f32]> = b_bufs.iter().map(|v| v.as_slice()).collect();
                let mut o_refs: Vec<&mut [f32]> =
                    o_bufs.iter_mut().map(|v| v.as_mut_slice()).collect();
                let a_view = PlanarView::new(&a_refs).expect("a");
                let b_view = PlanarView::new(&b_refs).expect("b");

                b.iter(|| {
                    if mixer.state() == cadence_crossfade::TransitionState::Completed {
                        mixer.reset_to_idle(0, 1.0);
                        mixer.arm_plan(plan);
                    }
                    let mut o_view = PlanarViewMut::new(&mut o_refs).expect("o");
                    let res = mixer
                        .process_planar(
                            a_view,
                            Some(IncomingSlice {
                                audio: b_view,
                                available_frames: n,
                            }),
                            &mut o_view,
                            None,
                        )
                        .expect("mix");
                    black_box(res.frames_processed)
                });
            });
        }
        group.finish();
    }
}

criterion_group!(benches, bench_gain_evaluators, bench_planar_mixer);
criterion_main!(benches);
