use std::cell::UnsafeCell;
use std::sync::atomic::{AtomicUsize, Ordering};

/// Lock-free, allocation-free Single-Producer Single-Consumer (SPSC) ring buffer
/// for passing interleaved stereo f32 PCM samples from the decode/DSP thread to
/// the real-time Oboe audio output callback.
pub struct SpscRingBuffer {
    buffer: Box<[UnsafeCell<f32>]>,
    capacity: usize,
    head: AtomicUsize,
    tail: AtomicUsize,
}

unsafe impl Send for SpscRingBuffer {}
unsafe impl Sync for SpscRingBuffer {}

impl SpscRingBuffer {
    /// Allocates a ring buffer holding `capacity` f32 samples (plus one sentinel slot).
    pub fn with_capacity(capacity: usize) -> Self {
        let alloc_len = capacity.max(1024) + 1;
        let mut storage = Vec::with_capacity(alloc_len);
        for _ in 0..alloc_len {
            storage.push(UnsafeCell::new(0.0f32));
        }
        Self {
            buffer: storage.into_boxed_slice(),
            capacity: alloc_len,
            head: AtomicUsize::new(0),
            tail: AtomicUsize::new(0),
        }
    }

    pub fn clear(&self) {
        let head = self.head.load(Ordering::Acquire);
        self.tail.store(head, Ordering::Release);
    }

    pub fn available_read(&self) -> usize {
        let head = self.head.load(Ordering::Acquire);
        let tail = self.tail.load(Ordering::Acquire);
        if head >= tail {
            head - tail
        } else {
            self.capacity - (tail - head)
        }
    }

    pub fn available_write(&self) -> usize {
        self.capacity.saturating_sub(1).saturating_sub(self.available_read())
    }

    /// Producer-only write. Returns the number of f32 samples written without blocking.
    pub fn push_slice(&self, input: &[f32]) -> usize {
        let head = self.head.load(Ordering::Relaxed);
        let tail = self.tail.load(Ordering::Acquire);

        let free = if head >= tail {
            (self.capacity - 1) - (head - tail)
        } else {
            (tail - head) - 1
        };

        let to_write = input.len().min(free);
        if to_write == 0 {
            return 0;
        }

        let first_part = to_write.min(self.capacity - head);
        for (i, sample) in input[..first_part].iter().enumerate() {
            // SAFETY: SPSC guarantee — producer owns slots [head, head + to_write).
            unsafe {
                *self.buffer[head + i].get() = *sample;
            }
        }
        let remaining = to_write - first_part;
        for (i, sample) in input[first_part..to_write].iter().enumerate() {
            unsafe {
                *self.buffer[i].get() = *sample;
            }
        }

        let next_head = (head + to_write) % self.capacity;
        self.head.store(next_head, Ordering::Release);
        let _ = remaining;
        to_write
    }

    /// Consumer-only read. Zero heap allocations and zero locks for Oboe callback safety.
    /// Returns the number of f32 samples copied into `output`.
    pub fn pop_slice(&self, output: &mut [f32]) -> usize {
        let tail = self.tail.load(Ordering::Relaxed);
        let head = self.head.load(Ordering::Acquire);

        let available = if head >= tail {
            head - tail
        } else {
            self.capacity - (tail - head)
        };

        let to_read = output.len().min(available);
        if to_read == 0 {
            return 0;
        }

        let first_part = to_read.min(self.capacity - tail);
        for (i, dst) in output[..first_part].iter_mut().enumerate() {
            // SAFETY: SPSC guarantee — consumer owns slots [tail, tail + to_read).
            *dst = unsafe { *self.buffer[tail + i].get() };
        }
        for (i, dst) in output[first_part..to_read].iter_mut().enumerate() {
            *dst = unsafe { *self.buffer[i].get() };
        }

        let next_tail = (tail + to_read) % self.capacity;
        self.tail.store(next_tail, Ordering::Release);
        to_read
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ringbuf_lockfree_spsc_preserves_order_and_wraps() {
        let rb = SpscRingBuffer::with_capacity(1024);
        let chunk_a: Vec<f32> = (0..700).map(|i| i as f32).collect();
        assert_eq!(rb.push_slice(&chunk_a), 700);
        assert_eq!(rb.available_read(), 700);

        let mut out_a = vec![0.0f32; 500];
        assert_eq!(rb.pop_slice(&mut out_a), 500);
        assert_eq!(out_a[0], 0.0);
        assert_eq!(out_a[499], 499.0);

        // Wrap around tail/head boundary
        let chunk_b: Vec<f32> = (1000..1700).map(|i| i as f32).collect();
        let written = rb.push_slice(&chunk_b);
        assert_eq!(written, 700);

        let mut out_b = vec![0.0f32; 900];
        assert_eq!(rb.pop_slice(&mut out_b), 900);
        assert_eq!(out_b[0], 500.0);
        assert_eq!(out_b[199], 699.0);
        assert_eq!(out_b[200], 1000.0);
        assert_eq!(out_b[899], 1699.0);
        assert_eq!(rb.available_read(), 0);
    }
}
