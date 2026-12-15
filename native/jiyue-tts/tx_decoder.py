"""NumPy reference for the 16 and 22 kHz VoiceAI inverse flow and vocoder."""

import numpy as np


def _leaky(x, slope):
    return np.where(x < 0, x * slope, x)


def _convolution(layer, x):
    p = layer.params
    channels, kernel, dilation, stride, pad = (p[i] for i in range(5))
    w = layer.weights[0].reshape(channels, x.shape[0], kernel)
    frames = x.shape[1]
    if layer.op == 8:
        # The two-dimensional layers have singleton height. Scatter each input
        # frame's taps, overlapping successive frames, then crop the padding.
        width = (frames - 1) * stride + kernel
        y = np.zeros((channels, width), np.float32)
        for i in range(kernel):
            y[:, i:i + frames * stride:stride] += np.ascontiguousarray(w[:, :, i]) @ x
        y = y[:, pad:width - p[15]]
    else:
        if stride != 1 or dilation * (kernel - 1) != 2 * pad:
            raise ValueError(f"unexpected convolution at {layer.index}")
        y = np.zeros((channels, frames), np.float32)
        for i in range(kernel):
            offset = dilation * i - pad
            start, end = max(0, -offset), min(frames, frames - offset)
            if end > start:
                y[:, start:end] += np.ascontiguousarray(w[:, :, i]) @ x[:, start+offset:end+offset]
    if p[5]:
        y += layer.weights[1][:, None]
    return _leaky(y, p[10][0]) if p.get(9) == 2 else y


def decode(graph, latent):
    """Return mono float32 samples for a [channels, frames] latent tensor."""
    latent = np.asarray(latent, dtype=np.float32)
    if (latent.ndim != 2 or not latent.shape[1] or latent.shape[0] != graph[4].params[0]
            or not np.isfinite(latent).all()):
        raise ValueError("invalid decoder input")
    blobs = {graph[0].outputs[0]: latent}
    for layer in graph[1:]:
        op, p = layer.op, layer.params
        # Each Split output has one consumer. Retire tensors immediately to
        # bound memory usage for long sentences at the highest sample rate.
        args = [blobs.pop(i) for i in layer.inputs]
        x = args[0]
        if op == "Flip":
            y = np.flip(x, p[0])
        elif op == 31:
            blobs.update(zip(layer.outputs, np.split(x, [p[0][0]], axis=p[1])))
            continue
        elif op == 33:
            blobs.update(dict.fromkeys(layer.outputs, x))
            continue
        elif op in (81, 8):
            y = _convolution(layer, x)
        elif op == 35:
            y = np.tanh(x)
        elif op == 30:
            with np.errstate(over="ignore"):
                y = 1 / (1 + np.exp(-x))
        elif op == 40:
            rhs = p[2] if p.get(1) else args[1]
            y = (np.add, np.subtract, np.multiply, np.divide)[p[0]](x, rhs)
        elif op == 5:
            y = np.concatenate(args, axis=p[0])
        elif op == 26:
            y = _leaky(x, p[0])
        elif op == 27:
            y = x  # Insert/remove the singleton height around each upsampler.
        else:
            raise ValueError(f"unsupported decoder operator {op} at {layer.index}")
        blobs[layer.outputs[0]] = y
    if y.shape != (1, latent.shape[1] * 256) or not np.isfinite(y).all():
        raise ValueError("invalid decoder output")
    return y.ravel()
