"""Experimental 16 kHz X40 acoustic feature renderer for offline alignment tests.

The frequency transform and band boundaries follow the 40-coefficient mode.
Pulse timing, noise and overlap-add are independent approximations. This module
does not read a vendor library, a recording, or another speaker's parameters.
"""

import numpy as np

RATE = 16000
HOP = 80
FFT = 512
_BANDS = np.searchsorted([31, 63, 127, 191, 256], np.arange(FFT // 2 + 1))


def _frequency_transform():
    # The recurrence is linear. Apply it to the basis once rather than running
    # the inner feedback loop in Python for every incoming acoustic frame.
    result = np.zeros((40, 45))
    alpha = -.42
    for i in reversed(range(40)):
        prev = result.copy()
        result[:, 0] = alpha * prev[:, 0]
        result[i, 0] += 1
        result[:, 1] = (1 - alpha**2) * prev[:, 0] + alpha * prev[:, 1]
        for j in range(2, 45):
            result[:, j] = prev[:, j - 1] + alpha * (prev[:, j] - result[:, j - 1])
    result[:, 1:] *= 2
    return result


_WARP = _frequency_transform()


def _frames(values):
    a = np.asarray(values, dtype=np.float64)
    if a.ndim != 2 or a.shape[1] != 50 or not len(a) or not np.isfinite(a).all():
        raise ValueError("Expected finite, nonempty [frames, 50] acoustic features")
    return a


def denormalize(standardized, stats):
    """Convert network output to physical features with the DAT Q7 rounding."""
    stats = np.asarray(stats, dtype=np.float32)
    if stats.shape != (2, 50) or not np.isfinite(stats).all() or np.any(stats[1] <= 0):
        raise ValueError("Invalid DAT mean / inverse deviation")
    values = _frames(standardized).astype(np.float32) / stats[1] + stats[0]
    fixed = np.trunc(values * 128 + .5)
    if not np.isfinite(fixed).all() or np.max(abs(fixed)) > 32767:
        raise ValueError("Out-of-range acoustic output")
    return fixed / 128


def _filters(frames):
    # A scalar gain in the log spectrum cancels during power normalization.
    # The first coefficient also encodes the target log10 energy.
    cep = frames[:, :40] @ _WARP
    log_h = np.fft.rfft(cep, FFT)
    h = np.exp(log_h - log_h.real.max(axis=1, keepdims=True))
    power = (abs(h[:, 0])**2 + abs(h[:, -1])**2 +
             2 * (abs(h[:, 1:-1])**2).sum(axis=1)) / FFT
    h *= np.sqrt(10.0**frames[:, :1] / power[:, None])
    noise = 10.0**(np.minimum(frames[:, 45:50], 0) / 20)
    noise[frames[:, 44] < .5] = 1
    noise = noise[:, _BANDS]
    return h * np.sqrt(1 - noise**2), h * noise


def _pitch(frames):
    # Smooth inside a voiced run only. The delta/acceleration channels merit
    # further comparison with reference F0 trajectories.
    voiced = frames[:, 44] >= .5
    f0 = np.full(len(frames), 100.0)
    edges = np.flatnonzero(np.diff(np.r_[False, voiced, False]))
    for start, end in edges.reshape(-1, 2):
        log_f0 = np.pad(frames[start:end, 41], 1, mode="edge")
        f0[start:end] = np.exp(np.convolve(log_f0, [.25, .5, .25], "valid"))
    return np.clip(f0, 16, RATE)


def _noise(n, seed):
    # Counter hashing makes a block reproducible in C without mutable global
    # random state. The four bytes sum to a centered, unit-variance excitation.
    x = np.arange(n, dtype=np.uint32) + np.uint32(seed) + np.uint32(1)
    x = (x ^ (x >> 16)) * np.uint32(0x7feb352d)
    x = (x ^ (x >> 15)) * np.uint32(0x846ca68b)
    x ^= x >> 16
    total = sum((x >> shift) & 255 for shift in (0, 8, 16, 24))
    return (total.astype(np.float64) - 510) / np.sqrt(21845.0)


def render(frames, seed=0):
    """Render a short utterance, in floating-point PCM16 units, before clipping."""
    frames = _frames(frames)
    if np.max(abs(frames[:, 0])) > 16 or np.max(abs(frames[:, 41])) > 16:
        raise ValueError("Implausible energy or pitch")
    n = len(frames) * HOP
    f0 = np.interp(np.arange(n), np.arange(len(frames)) * HOP + HOP / 2, _pitch(frames))
    phase = .5 + np.cumsum(f0 / RATE)
    # Fractional pulse positions prevent one-sample jitter at period crossings.
    indices = np.flatnonzero(np.diff(np.floor(phase), prepend=0))
    period = RATE / f0[indices]
    fraction = np.clip((phase[indices] % 1) * period, 0, 1)
    pulses = np.zeros(n)
    s = np.sqrt(.4)
    k = np.arange(-24, 24)
    for begin in range(0, len(indices), 4096):
        stop = min(begin + 4096, len(indices))
        pos = indices[begin:stop]
        w = fraction[begin:stop]
        amp = np.sqrt(period[begin:stop])
        x = k[None, :] + w[:, None]
        kernel = (7/12*np.sinc(.91*x) + 5/24*(np.sinc(.91*(x+s)) +
                                                np.sinc(.91*(x-s)))) * (
            .42 + .5*np.cos(np.pi*x/24) + .08*np.cos(2*np.pi*x/24))
        kernel /= kernel.sum(axis=1, keepdims=True)
        for col, offset in enumerate(k):
            valid = (pos + offset >= 0) & (pos + offset < n)
            np.add.at(pulses, pos[valid] + offset, amp[valid] * kernel[valid, col])
    noise = _noise(n, seed)
    # Complementary linear cross-fades on the input avoid discontinuities at
    # adjacent filters. Each source window is exactly two hops long.
    ramp = (np.arange(HOP) + .5) / HOP
    window = np.r_[ramp, 1 - ramp]
    sources = np.pad(np.stack([pulses, noise]), ((0, 0), (HOP // 2, HOP // 2)))
    windows = np.lib.stride_tricks.sliding_window_view(sources, 2 * HOP, axis=1)[:, ::HOP]
    output = np.zeros(n + FFT)
    for start in range(0, len(frames), 128):
        batch = slice(start, start + 128)
        harmonic, aperiodic = _filters(frames[batch])
        p, a = np.fft.rfft(windows[:, batch] * window, FFT)
        waves = np.fft.irfft(p * harmonic + a * aperiodic, FFT)
        for i, wave in enumerate(waves, start=start):
            output[i * HOP:i * HOP + FFT] += wave
    return output[HOP // 2:HOP // 2 + n].astype(np.float32)
