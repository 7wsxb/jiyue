"""Experimental acoustic inference for the five local Sogou backends, graphs 3–4."""

import numpy as np

from sogou_encoder import gru_step, project, sigmoid


def _tensors(data, layer):
    for t in layer["tensors"]:
        view = np.frombuffer(data, t["dtype"], t["count"], t["offset"])
        yield view / np.float32(t["scale"]) if "scale" in t else view


def _linear(data, layer, x):
    bias, weight = _tensors(data, layer)
    return project(x, weight) + bias


def _latent(data, layers, x):
    frames = len(x)
    saved = {}
    for layer in layers:
        op, p, width = layer["op"], layer["params"], layer["output"]
        if op == 0x402:
            x = x + next(_tensors(data, layer))
        elif op == 0x1103 and p[1:] == [0, 0, 0]:
            x = np.pad(x, ((p[0], 0), (0, 0)))
        elif op == 0x1800:
            k, stride, left, right, dilation, groups, bias = p
            w, *rest = _tensors(data, layer)
            if (left, right, dilation) != (0, 0, 1):
                raise ValueError("unexpected VAE receptive field")
            windows = np.lib.stride_tricks.sliding_window_view(x, k, axis=0)[::stride]
            if groups == 1:
                x = project(windows.reshape(len(windows), -1), w)
            elif groups == width == layer["input"]:
                x = np.zeros((len(windows), width), np.float32)
                for j in range(k):
                    x += windows[:, :, j].astype(np.float64) * w.reshape(width, k)[:, j]
            else:
                raise ValueError("unexpected VAE convolution groups")
            if bias:
                x += rest[0]
        elif op == 0x1100:
            saved[p[0]] = x
        elif op == 0x1101 and len(p) == 2 and p[1] == 1:
            x = np.concatenate((saved.pop(p[0]), x), axis=1)
        elif op == 0x408 and p == [1.0, 1.0]:
            x = x[:, :width] + x[:, width:]
        elif op == 0x100:
            x = _linear(data, layer, x)
        elif op == 0x209:
            x = x[:, :width] * sigmoid(x[:, width:])
        elif op == 0x203:
            x = np.maximum(x, 0)
        elif op == 0x1101 and p == list(range(8)):
            x = np.tile(x, (1, 8))
        elif op == 0x1200:
            x = x.reshape(-1, width)
        else:
            raise ValueError(f"unsupported VAE operation {op:#x}")
        if x.shape[1] != width:
            raise ValueError(f"VAE width mismatch at {layer['offset']}")
    return x[:frames]


def _quantize(x):
    peak = np.max(np.abs(x))
    scale = np.float32(127) / peak if peak else np.float32(1)
    rounded = x * scale + np.copysign(np.float32(.5), x)
    return np.clip(rounded, -127, 127).astype(np.int32), scale


def _batches(counts):
    # The duration model gets two phones per call. The two 3-tap convolutions
    # delay two labels until the final call. Reshape carries an unpaired row.
    ends = np.cumsum(counts) // 2
    return np.diff(np.r_[0, ends[1:-3:2], ends[-1]])


def _gru(data, layer, x, batches):
    """Run FixedGru (0x80d) with one input scale per call and one per hidden row."""
    h = layer["output"]
    wi, wh, bi, bh = layer["tensors"]

    def matrix(t):
        return np.frombuffer(data, "i1", t["count"], t["offset"]).reshape(3 * h, -1).astype(np.int32)

    def bias(t):
        return np.frombuffer(data, "i1", t["count"], t["offset"]) / np.float32(t["scale"])

    input_weight, recurrent = matrix(wi), matrix(wh)
    input_bias, recurrent_bias = bias(bi), bias(bh)
    state = np.zeros(h, np.float32)
    output = np.empty((len(x), h), np.float32)
    start = 0
    for count in batches:
        q, scale = _quantize(x[start:start + count])
        ratio = np.float32(1) / scale / np.float32(wi["scale"])
        gates = (q @ input_weight.T).astype(np.float32) * ratio + input_bias
        for row in gates:
            qh, state_scale = _quantize(state)
            hidden = (recurrent @ qh).astype(np.float32) / np.float32(wh["scale"]) / state_scale
            state = gru_step(state, row, hidden, recurrent_bias)
            output[start] = state
            start += 1
    if start != len(x):
        raise ValueError("incomplete FixedGru input")
    return output


def _resample_mel(mel, speed):
    # DurIAN positions are float32. Mixing the adjacent rows uses float64.
    scale = np.float32(1) / np.float32(speed)
    if len(mel) == 1 or abs(float(scale) - 1) <= 1e-6:
        return mel
    positions = np.arange(2 * len(mel), dtype=np.float32) / scale
    positions = positions[positions < len(mel) - 1]
    left = positions.astype(np.intp)
    mix = (positions - left)[:, None]
    return (mel[left] * (1 - mix) + mel[left + 1] * mix).astype(np.float32)


def decode(data, networks, encoded, log_duration, speed=1):
    """Expand per-phone durations, predict latent features and return normalized mel."""
    encoded = np.asarray(encoded, dtype=np.float32)
    log_duration = np.asarray(log_duration, dtype=np.float32).reshape(-1)
    if (encoded.shape != (len(log_duration), 256) or not len(encoded)
            or not np.isfinite(encoded).all() or not np.isfinite(log_duration).all()):
        raise ValueError("expected finite [phones,256] states and matching durations")
    if not .5 <= speed <= 2:
        raise ValueError("expected Sogou speed in [0.5, 2]")
    counts = np.ceil(np.exp(np.clip(log_duration, 0, 4))).clip(1, 40).astype(int)
    counts[-1] += 2 - counts.sum() % 2
    starts = np.cumsum(counts) - counts
    position = np.arange(counts.sum()) - np.repeat(starts, counts)
    duration = np.log(1 + np.repeat(counts, counts) * .01).astype(np.float32)
    progress = np.log(1 + position * .01) / duration
    frames = np.column_stack((np.repeat(encoded, counts, axis=0), progress.astype(np.float32)))
    latent = _latent(data, networks[2], frames)
    layers = networks[3]
    x = np.column_stack((frames, latent)) + next(_tensors(data, layers[0]))
    x = x.reshape(-1, 520)
    batches = _batches(counts)
    for layer in layers[2:4]:
        x = _gru(data, layer, x, batches)
    mel = _linear(data, layers[4], x).reshape(-1, 80)[::2]
    if not np.isfinite(mel).all():
        raise ValueError("nonfinite acoustic output")
    return _resample_mel(np.clip(mel, 0, 1), speed)
