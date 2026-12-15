"""Experimental acoustic inference for the five local Sogou backends, graphs 3–4."""

import numpy as np


def _tensors(data, layer):
    for t in layer["tensors"]:
        view = np.frombuffer(data, t["dtype"], t["count"], t["offset"])
        yield view / np.float32(t["scale"]) if "scale" in t else view


def _linear(data, layer, x):
    bias, weight = _tensors(data, layer)
    return x @ weight.reshape(len(bias), -1).T + bias


def _sigmoid(x):
    return 1 / (1 + np.exp(np.clip(-x, -80, 80)))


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
                x = windows.reshape(len(windows), -1) @ w.reshape(width, -1).T
            elif groups == width == layer["input"]:
                x = (windows * w.reshape(width, k)).sum(axis=2)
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
            x = x[:, :width] * _sigmoid(x[:, width:])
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


def _gru(data, layer, x):
    h = layer["output"]
    wi, wh, bi, bh = _tensors(data, layer)
    gates = x @ wi.reshape(3 * h, -1).T + bi
    state = np.zeros(h, np.float32)
    output = np.empty((len(x), h), np.float32)
    recurrent = wh.reshape(3 * h, h)
    for i, row in enumerate(gates):
        hidden = recurrent @ state + bh
        rz = _sigmoid(row[:2*h] + hidden[:2*h])
        candidate = np.tanh(row[2*h:] + rz[:h] * hidden[2*h:])
        state = candidate + rz[h:] * (state - candidate)
        output[i] = state
    return output


def decode(data, networks, encoded, log_duration):
    """Expand per-phone durations, predict latent features and return normalized mel."""
    encoded = np.asarray(encoded, dtype=np.float32)
    log_duration = np.asarray(log_duration, dtype=np.float32).reshape(-1)
    if (encoded.shape != (len(log_duration), 256) or not len(encoded)
            or not np.isfinite(encoded).all() or not np.isfinite(log_duration).all()):
        raise ValueError("expected finite [phones,256] states and matching durations")
    counts = np.ceil(np.exp(np.clip(log_duration, 0, 4))).clip(1, 40).astype(int)
    starts = np.cumsum(counts) - counts
    position = np.arange(counts.sum()) - np.repeat(starts, counts)
    progress = np.log1p(position * .01) / np.log1p(np.repeat(counts, counts) * .01)
    frames = np.column_stack((np.repeat(encoded, counts, axis=0), progress.astype(np.float32)))
    latent = _latent(data, networks[2], frames)
    layers = networks[3]
    x = np.column_stack((frames, latent)) + next(_tensors(data, layers[0]))
    if len(x) % 2:
        x = np.vstack((x, x[-1]))
    x = x.reshape(-1, 520)
    for layer in layers[2:4]:
        x = _gru(data, layer, x)
    mel = _linear(data, layers[4], x).reshape(-1, 80)[::2]
    if not np.isfinite(mel).all():
        raise ValueError("nonfinite acoustic output")
    return np.clip(mel, 0, 1)
