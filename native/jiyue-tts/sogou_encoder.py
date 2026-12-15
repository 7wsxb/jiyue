"""Experimental CPU reference for the Sogou encoder and duration networks.

Weights are read directly from the parsed backend. Quantized layers use float32
arithmetic after dequantization. The result has not been matched to SDK frames.
"""

import numpy as np


def tensors(data, layer):
    """View or dequantize a layer's serialized tensors in declaration order."""
    result = []
    for t in layer["tensors"]:
        a = np.frombuffer(data, t["dtype"], t["count"], t["offset"])
        if "scale" in t:
            a = a.astype(np.float32) / np.float32(t["scale"])
        result.append(a)
    return result


def gru(x, weights, reverse=False):
    """One reset-after GRU direction with gate order reset, update, candidate."""
    wi, wh, bi, bh = weights
    hidden = bi.size // 3
    input_gates = (x @ wi.reshape(3 * hidden, x.shape[1]).T + bi).reshape(-1, 3, hidden)
    recurrent = wh.reshape(3 * hidden, hidden)
    h = np.zeros(hidden, np.float32)
    out = np.empty((len(x), hidden), np.float32)
    for pos in (range(len(x) - 1, -1, -1) if reverse else range(len(x))):
        a = input_gates[pos]
        b = (recurrent @ h + bh).reshape(3, hidden)
        r, z = 1 / (1 + np.exp(-np.clip(a[:2] + b[:2], -80, 80)))
        candidate = np.tanh(a[2] + r * b[2])
        h = candidate + z * (h - candidate)
        out[pos] = h
    return out


def _same_conv(data, layer, x):
    kernel, stride, left, right, dilation, groups, bias = layer["params"]
    if not (stride == dilation == groups == bias == 1 and left + right == kernel - 1):
        raise ValueError("Unsupported encoder convolution")
    w, b = tensors(data, layer)
    padded = np.pad(x, ((left, right), (0, 0)))
    # Stored axis order is output, input, kernel. View each window that way.
    windows = np.lib.stride_tricks.sliding_window_view(padded, kernel, axis=0)
    return windows.reshape(len(x), -1) @ w.reshape(layer["output"], -1).T + b


def encode(data, networks, labels, language_ids):
    """Return (N x 256 encoder states, N raw durations) for N x 235 labels."""
    enc, dur = networks[:2]
    if ([layer["op"] for layer in enc] != [0x1800, 0x409, 0x203] * 3
            + [0x110, 0x1100, 0x111, 0x101, 0x1101, 0x408]
            or [layer["op"] for layer in dur] != [0x402] + [0x1800, 0x406, 0x203] * 2
            + [0x100, 0x203]):
        raise ValueError("Unexpected Sogou encoder or duration graph")
    x = np.asarray(labels, dtype=np.float32)
    ids = np.asarray(language_ids)
    if x.ndim != 2 or not len(x) or x.shape[1] != enc[0]["input"] or not np.isfinite(x).all():
        raise ValueError("Expected finite, nonempty phoneme labels")
    if (ids.shape != (len(x),) or ids.dtype.kind not in "iu" or ids.min() < 0
            or ids.max() >= enc[11]["params"][0]):
        raise ValueError("Expected one valid language ID per label")
    for idx in (0, 3, 6):
        x = _same_conv(data, enc[idx], x)
        norm = enc[idx + 1]
        mean, variance, weight, bias = tensors(data, norm)
        x = np.maximum((x - mean) * (weight / np.sqrt(variance + norm["params"][0])) + bias, 0)

    weights = tensors(data, enc[9])
    states = np.concatenate((gru(x, weights[:4]), gru(x, weights[4:], reverse=True)), axis=1)
    embedding = tensors(data, enc[11])[0].reshape(enc[11]["params"][0], -1)[ids]
    projection = tensors(data, enc[12])[0].reshape(enc[12]["output"], -1)
    if enc[14]["params"] != [1.0, 1.0] or enc[13]["params"][:1] != enc[10]["params"]:
        raise ValueError("Unexpected encoder residual")
    states += embedding @ projection.T

    x = states + tensors(data, dur[0])[0]
    for idx in (1, 4):
        x = _same_conv(data, dur[idx], x)
        norm = dur[idx + 1]
        gain, bias = tensors(data, norm)
        centered = x - x.mean(axis=1, keepdims=True)
        deviation = np.sqrt((centered ** 2).mean(axis=1, keepdims=True) + norm["params"][1])
        x = np.maximum(centered / deviation * gain + bias, 0)
    bias, weight = tensors(data, dur[7])
    raw = np.maximum(x @ weight + bias, 0)
    if not np.isfinite(states).all() or not np.isfinite(raw).all():
        raise ValueError("Nonfinite Sogou encoder output")
    return states, raw
