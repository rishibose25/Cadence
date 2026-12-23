use std::hint::black_box;

use cadence_core::crossfade::{
    CrossfadeMixer, CurveLaw, GainLut, LowBandPolicy, PerBlockGainRamp, PlannedBy, RotatingPhasor,
    TransitionPlan,
};
use criterion::{criterion_group, criterion_main, BenchmarkId, Criterion, Throughput};

fn bench_gain_evaluators(c: &mut Criterion) {
    let mut group = c.benchmark_group("gain_evaluation_512_frames");
    let frames = 512usize;
    let total_frames = 48_000u64 * 6;
    let lut = GainLut::global();
    group.throughput(Throughput::Elements(frames as u64));

    group.bench_function("lut_linear_interp", |b| {
        b.iter(|| {
            let mut acc = 0.0f32;
            for k in 0..frames {
                let p = (k as f32) / (total_frames as f32);
                let (go, gi) = lut.eval(CurveLaw::EqualPower, black_box(p));
                acc += go + gi;
            }
            black_box(acc)
        });
    });

    group.bench_function("per_block_ramp", |b| {
        b.iter(|| {
            let mut ramp = PerBlockGainRamp::new(
                CurveLaw::EqualPower,
                0.0,
                frames as f64 / total_frames as f64,
                frames,
            );
            let mut acc = 0.0f32;
            for _ in 0..frames {
                let (go, gi) = ramp.next_gains();
                acc += go + gi;
            }
            black_box(acc)
        });
    });

    group.bench_function("rotating_phasor_f64", |b| {
        b.iter(|| {
            let mut phasor = RotatingPhasor::new(0.0, total_frames);
            let mut acc = 0.0f32;
            for _ in 0..frames {
                let (go, gi) = phasor.next_equal_power_gains();
                acc += go + gi;
            }
            black_box(acc)
        });
    });

    group.finish();
}

fn bench_crossfade_mixer(c: &mut Criterion) {
    let mut group = c.benchmark_group("crossfade_mixer_48khz");

    for &(label, channels) in &[("stereo_2ch", 2usize), ("atmos_bed_7_1_4_12ch", 12usize)] {
        for &block_frames in &[96usize, 256, 512, 4096] {
            group.throughput(Throughput::Elements(block_frames as u64));

            let a_planes: Vec<Vec<f32>> = (0..channels)
                .map(|ch| {
                    (0..block_frames)
                        .map(|f| ((f + ch) as f32 * 0.01).sin() * 0.35)
                        .collect()
                })
                .collect();
            let b_planes: Vec<Vec<f32>> = (0..channels)
                .map(|ch| {
                    (0..block_frames)
                        .map(|f| ((f + ch) as f32 * 0.02).cos() * 0.35)
                        .collect()
                })
                .collect();
            let mut out_planes = vec![vec![0.0f32; block_frames]; channels];

            let mut mixer = CrossfadeMixer::new(48_000, channels);
            mixer.arm_plan(TransitionPlan {
                plan_id: 1,
                start_frame_out: 0,
                start_frame_in: 0,
                len_frames: 48_000 * 600, // keep active across benchmark iterations
                curve: CurveLaw::EqualPower,
                low_policy: LowBandPolicy::FullBand,
                tempo_ramp: None,
                gain_out_db: -1.5,
                gain_in_db: -1.0,
                headroom_db: 0.0,
                planned_by: PlannedBy::Default,
                valid: true,
            });

            group.bench_with_input(
                BenchmarkId::new(label, block_frames),
                &block_frames,
                |b, &frames| {
                    let a_refs: Vec<&[f32]> = a_planes.iter().map(Vec::as_slice).collect();
                    let b_refs: Vec<&[f32]> = b_planes.iter().map(Vec::as_slice).collect();
                    let mut out_refs: Vec<&mut [f32]> =
                        out_planes.iter_mut().map(Vec::as_mut_slice).collect();

                    b.iter(|| {
                        mixer.process_planar(
                            black_box(&a_refs),
                            black_box(&b_refs),
                            black_box(&mut out_refs),
                            channels,
                            frames,
                        );
                    });
                },
            );
        }
    }

    group.finish();
}

criterion_group!(benches, bench_gain_evaluators, bench_crossfade_mixer);
criterion_main!(benches);
