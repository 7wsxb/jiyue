"""VoiceAI initial-consonant F0 correction between flowdec and pause blending.

Addresses refer to the arm64 build identified in voiceai_graph.py. Analysis
and resynthesis are separate signal-processing routines supplied by the caller.
"""

import numpy as np


_INITIALS = ("x", "c", "s", "zh", "ch", "sh")


def _runs(mask):
    return np.flatnonzero(np.diff(mask, prepend=False, append=False)).reshape(-1, 2)


def _regions(mask, rate):
    # 0x643e30: expand by 10 ms on each side, merging touching intervals.
    margin = (rate * 10 + 500) // 1000
    start = end = None
    for a, b in _runs(mask):
        left = max(0, a - margin)
        if start is None or left > end:
            if start is not None:
                yield start, end
            start = left
        end = min(mask.size, b + margin)
    if start is not None:
        yield start, end


def _frames(x, mask, rate):
    # 0x643c74, 0x644200: round each 5 ms boundary independently. At 22.05
    # kHz the analysis window truncates to 551 samples, the hop to 110.
    width = rate * 25 // 1000
    selected = np.zeros(x.size * 1000 // (rate * 5) + 1, dtype=bool)
    bounds = np.minimum(x.size, (np.arange(selected.size + 1) * rate * 5 + 500) // 1000)
    count = np.searchsorted(bounds[:-1], x.size - width, side="right")
    if count:
        # 0x64477c..0x644bf4: use complete forward windows only. The band
        # ratios sum magnitudes, while the energy gate uses windowed RMS.
        windows = x[bounds[:count, None] + np.arange(width)] * np.hanning(width)
        rms = np.sqrt(np.mean(windows**2, axis=1))
        magnitude = np.abs(np.fft.rfft(windows))
        freq = np.arange(magnitude.shape[1]) * rate / width
        total = magnitude.sum(axis=1) + 1e-12
        high = magnitude[:, freq > 3000].sum(axis=1) / total
        mid = magnitude[:, (freq >= 1000) & (freq <= 3000)].sum(axis=1) / total
        eligible = np.logical_or.reduceat(mask, bounds[:count + 1])[:-1]
        selected[:count] = eligible & (rms > .05 * rms.max()) & (
            ((high > .60) & (mid < .15)) | ((high > .55) & (mid >= .30)))
    return bounds, selected


def correct_initials(profile, ids, durations, pcm, backend):
    """Apply the original frame selection and crossfade to one decoded group.

    backend.analyze(x, rate, options) returns an analysis with f0 and hop.
    backend.synthesize(analysis, new_f0, rate, sample_count) returns doubles.
    The original analysis retains its unmodified F0 contour.
    """
    out = np.array(pcm, dtype=np.float32, copy=True)
    ids, durations = np.asarray(ids), np.asarray(durations)
    rate, hop = profile.sample_rate, profile.hop_length
    if (out.ndim != 1 or ids.ndim != 1 or durations.shape != ids.shape
            or durations.dtype.kind not in "iu" or np.any(durations < 1)
            or hop < 1 or sum(map(int, durations)) * hop != out.size):
        raise ValueError("invalid VoiceAI token durations or PCM length")
    # 0x64a680, 0x644e2c: include only the immediately preceding pad.
    if any(phone not in profile.ids for phone in (*_INITIALS, "_")):
        return out
    targets = np.isin(ids, [profile.ids[phone] for phone in _INITIALS])
    targets[:-1] |= (ids[:-1] == profile.ids["_"]) & targets[1:]
    mask = np.repeat(targets, durations.astype(np.int64) * hop)
    for start, end in _regions(mask, rate):
        region = out[start:end]
        x = region.astype(np.float64)
        allowed = mask[start:end]
        bounds, selected = _frames(x, allowed, rate)
        if not selected.any():
            continue
        # 0x644480..0x644548: frame period (ms), F0 floor and ceiling (Hz).
        analysis = backend.analyze(x, rate, (5.0, 71.0, 800.0))
        f0 = np.array(analysis.f0, dtype=np.float64, copy=True)
        if f0.shape != selected.shape or analysis.hop != rate * 5 // 1000:
            raise ValueError("unexpected VoiceAI F0 frame count or hop")
        f0[selected] = 0
        y = np.asarray(backend.synthesize(analysis, f0, rate, x.size), np.float64)
        if y.shape != x.shape:
            raise ValueError("unexpected VoiceAI resynthesis length")
        # 0x644558..0x6446e8: fade each run over five frames at most.
        for a, b in bounds[_runs(selected)]:
            count = b - a
            fade = min(count // 2, (rate * 25 + 500) // 1000)
            index = np.arange(count)
            weight = np.minimum(1., np.minimum(index, index[::-1]) / (fade - 1))
            update = allowed[a:b] & np.isfinite(y[a:b])
            w = weight[update]
            region[a:b][update] = y[a:b][update] * w + x[a:b][update] * (1 - w)
    return out
