"""CPU reference for the Sogou encoder, duration network and DurIAN gates."""

import numpy as np


def _exp_neg_abs(x):
    # libsgtts.so ARM64, 0x23fb30 and 0x2406d8. Split the approximate
    # exponent into a power of two and a fourth-degree mantissa correction.
    x = np.asarray(x, dtype=np.float32)
    bits = np.maximum(1065353216.0 - np.abs(x) * 12102203.0, 0).astype(np.uint32)
    t = ((bits & 0x7fffff) | 0x3f800000).view(np.float32)
    p = .01355574746 * t - .00219061994
    p = ((p * t + .16661714017) * t + .31214672327) * t + .50987100601
    return p * (bits & 0x7f800000).view(np.float32)


def sigmoid(x):
    e = _exp_neg_abs(x)
    return np.where(x > 0, np.float32(1), e) / (1 + e)


def gru_step(state, inputs, recurrent, bias):
    """Keep the original add/multiply order, including both update products."""
    n = 2 * len(state)
    r, z = sigmoid(inputs[:n] + recurrent[:n] + bias[:n]).reshape(2, -1)
    x = inputs[n:] + r * (recurrent[n:] + bias[n:])
    e = _exp_neg_abs(x)
    magnitude = 2 / (1 + e * e)
    candidate = np.where(x > 0, magnitude - 1, 1 - magnitude)
    return candidate - z * candidate + z * state


def tensors(data, layer):
    """View or dequantize a layer's serialized tensors in declaration order."""
    result = []
    for t in layer["tensors"]:
        a = np.frombuffer(data, t["dtype"], t["count"], t["offset"])
        if "scale" in t:
            a = a.astype(np.float32) / np.float32(t["scale"])
        result.append(a)
    return result


def project(x, weights):
    """Evalite's matrix product accumulates in input-channel order.

    Evaluate each multiply-add in double and round back to float32 once.
    BLAS-dependent rounding can flip a later int8 quantization decision.
    """
    width = x.shape[-1]
    w = weights.reshape(-1, width)
    y = np.zeros((len(x), len(w)), np.float32)
    for i in range(width):
        y += x[:, i, None].astype(np.float64) * w[None, :, i]
    return y


def _recurrent(h, weight):
    # ARM64 evalite_sgemv 0xcffe4: four NEON accumulators, then a fixed reduction.
    sums = np.zeros((len(weight), 16), np.float32)
    for k in range(0, len(h), 16):
        sums += weight[:, k:k+16] * h[k:k+16].astype(np.float64)
    a, b, c, d = np.split(sums, 4, axis=1)
    x, y, z, w = ((a + b) + (c + d)).T
    return x + y + z + w


def gru(x, weights, reverse=False):
    """One reset-after GRU direction with gate order reset, update, candidate."""
    wi, wh, bi, bh = weights
    hidden = bi.size // 3
    input_gates = project(x, wi) + bi
    recurrent = wh.reshape(-1, hidden)
    h = np.zeros(hidden, np.float32)
    out = np.empty((len(x), hidden), np.float32)
    for pos in (range(len(x) - 1, -1, -1) if reverse else range(len(x))):
        h = gru_step(h, input_gates[pos], _recurrent(h, recurrent), bh)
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
    return project(windows.reshape(len(x), -1), w) + b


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
        scale = weight / np.sqrt(variance + norm["params"][0])
        x = np.maximum(x * scale + (bias - mean * scale), 0)

    weights = tensors(data, enc[9])
    states = np.concatenate((gru(x, weights[:4]), gru(x, weights[4:], reverse=True)), axis=1)
    embedding = tensors(data, enc[11])[0].reshape(enc[11]["params"][0], -1)[ids]
    projection = tensors(data, enc[12])[0].reshape(enc[12]["output"], -1)
    if enc[14]["params"] != [1.0, 1.0] or enc[13]["params"][:1] != enc[10]["params"]:
        raise ValueError("Unexpected encoder residual")
    states += project(embedding, projection)

    x = states + tensors(data, dur[0])[0]
    for idx in (1, 4):
        x = _same_conv(data, dur[idx], x)
        norm = dur[idx + 1]
        gain, bias = tensors(data, norm)
        centered = x - x.mean(axis=1, dtype=np.float64, keepdims=True)
        deviation = np.sqrt((centered ** 2).mean(axis=1, keepdims=True) + norm["params"][1])
        x = np.maximum(centered * gain / deviation + bias, 0).astype(np.float32)
    bias, weight = tensors(data, dur[7])
    raw = np.maximum(project(x, weight).ravel() + bias, 0)
    if not np.isfinite(states).all() or not np.isfinite(raw).all():
        raise ValueError("Nonfinite Sogou encoder output")
    return states, raw
