"""Experimental NumPy inference for the 133-layer MelGAN graph in Sogou backends.

Input is a time-major array of acoustic features in the model's own scale.
This component does not infer features from text or normalize reference audio.
"""
import argparse
from pathlib import Path

import numpy as np


def _convolve(x, weight, bias, params, channels, first):
    kernel, stride, left, right, dilation, groups, _ = params
    if (stride, left, right) != (1, 0, 0):
        raise ValueError("unexpected MelGAN convolution geometry")
    n = len(x) - (kernel - 1) * dilation
    if n <= 0:
        raise ValueError("convolution exceeds available frames")
    inputs = x.shape[1] // groups
    outputs = channels // groups
    front = x.shape[1] == 80
    w = weight.reshape(groups, outputs, inputs, kernel).transpose(2, 3, 0, 1)
    src = x.reshape(len(x), groups, inputs)
    dst = np.zeros((n, groups, outputs), np.float32)
    if not front and bias is not None:
        dst[:] = bias.reshape(groups, outputs)
    # Evalite accumulates channel before tap. The dilated kernel swaps
    # the final pair in each group of twelve (libevalite_uapi 0x77640).
    order = np.arange(inputs * kernel)
    if dilation > 1:
        lanes = order.reshape(-1, 12)
        lanes[:, [10, 11]] = lanes[:, [11, 10]]
    # Float64 holds each float32 product until the accumulator rounds.
    taps = np.ascontiguousarray(w, dtype=np.float64)
    for i, k in zip(*np.divmod(order, kernel)):
        start = k * dilation
        dst += src[start:start+n, :, i, None] * taps[i, k]

    # The last one to three rows use separate FMUL and FADD instructions.
    # Later packets have a multiple of four rows at every residual layer.
    if not front and first % 4:
        start = first - first % 4
        tail = dst[start:first]
        tail[:] = 0 if bias is None else bias.reshape(groups, outputs)
        block = 2 if kernel == 7 else 4
        for i in range(0, inputs, block):
            part = np.zeros_like(tail)
            for a in range(i, i + block):
                for k in range(kernel):
                    lo = start + k * dilation
                    part += src[lo:lo+len(tail), :, a, None] * w[a, k]
            tail += part
    y = dst.reshape(n, channels)
    if front:
        y += bias
    return y


def _upsample(x, weight, bias, params, channels, first, step, stream):
    kernel, stride, left, right, extra, dilation, groups, _ = params
    if (left, right, extra, dilation, groups) != (0, 0, 0, 1, 1) or kernel != 2 * stride:
        raise ValueError("unexpected MelGAN transposed convolution geometry")
    # The two stride-wide halves of adjacent projections overlap. Evalite
    # processes four frames together and retains one frame between calls.
    size = len(x) + int(not stream)
    w = weight.reshape(x.shape[1], channels, kernel).transpose(0, 2, 1)
    w = np.ascontiguousarray(w, dtype=np.float64).reshape(len(w), 2, -1)
    y = np.tile(bias, (size, stride))
    boundary = np.zeros(size, bool)
    start = 0
    while start < len(x):
        end = min(len(x), start + step) if start else first
        origin = start - int(start > 0)
        boundary[origin + 4:end:4] = True
        boundary[end - (end - origin) % 4:end] = True
        start = end
    # Internal overlaps alternate the two taps per input channel. At a
    # boundary the prior block has already contributed a group of channels.
    current = np.pad(x, ((0, size - len(x)), (0, 0)))
    previous = np.pad(x[:size-1], ((1, 0), (0, 0)))
    block = 4 if stride == 4 else 2
    for mask, group in ((~boundary, 1), (boundary, block)):
        dst = y[mask]
        a, b = current[mask], previous[mask]
        for i in range(0, x.shape[1], group):
            if group == 1:
                dst += a[:, i, None] * w[i, 0]
                dst += b[:, i, None] * w[i, 1]
            else:
                for j in range(i, i + group):
                    dst += b[:, j, None] * w[j, 1]
                for j in range(i, i + group):
                    dst += a[:, j, None] * w[j, 0]
        y[mask] = dst
    return y.reshape(-1, channels)


def _features(mel):
    x = np.asarray(mel, dtype=np.float32)
    if x.ndim != 2 or x.shape[1] != 80 or len(x) == 0 or not np.isfinite(x).all():
        raise ValueError("expected a finite non-empty [frames, 80] mel array")
    return x


def vocode(data, networks, mel, *, stream=False):
    """Run graph 5 and its output filter.

    The default flushes all 320 samples per frame. With stream=True the
    ARM64 ten-frame calls leave 800 samples pending at the end.
    """
    x = _features(mel)
    frames = len(x)
    if stream and frames < 3:
        return np.empty(0, np.float32)
    first = min(frames, 10) if stream else frames
    step = 10
    saved = {}
    for layer in networks[4]:
        op, p, width = layer["op"], layer["params"], layer["output"]
        if op == 0x1103 and p[2:] == [0, 0]:
            x = np.pad(x, ((p[0], 0 if stream else p[1]), (0, 0)))
            first += p[0] if stream else p[0] + p[1]
        elif op in (0x1000, 0x1001):
            weights = [np.frombuffer(data, dtype=t["dtype"], count=t["count"], offset=t["offset"])
                       for t in layer["tensors"]]
            bias = weights[1] if p[-1] else None
            if op == 0x1000:
                first -= (p[0] - 1) * p[4]
                x = _convolve(x, weights[0], bias, p, width, first)
            else:
                x = _upsample(x, weights[0], bias, p, width, first, step, stream)
                first = (first + int(not stream)) * p[1]
                step *= p[1]
        elif op == 0x205:
            x = np.maximum(x, x * p[0])
        elif op == 0x1100:
            saved[p[0]] = x, first
        elif op == 0x1104 and p[1] == 0 and p[0].endswith(":") and p[0][:-1].isdigit():
            limit = int(p[0][:-1])
            x = x[limit:]
            first -= limit
        elif op == 0x1101 and p[1:] in ([], [1]):
            skip, first = saved.pop(p[0])
            x = np.concatenate((skip, x), axis=1) if p[1:] else skip
        elif op == 0x408 and p == [1.0, 1.0]:
            x = x[:, :width] + x[:, width:]
        else:
            raise ValueError(f"unsupported MelGAN operation {op:#x} at {layer['offset']}")
        if x.shape[1] != width:
            raise ValueError(f"unexpected MelGAN output width at {layer['offset']}")
    if saved or x.shape != (frames * 80 - (200 if stream else 0), 4) or not np.isfinite(x).all():
        raise ValueError("invalid MelGAN output")
    pcm = x.reshape(-1)
    # First-order pre-emphasis uses the preceding unfiltered sample.
    pcm[1:] -= np.float32(.3) * pcm[:-1]
    return pcm


def vocode_chunks(data, networks, mel, chunk_frames=32):
    """Yield contiguous PCM blocks, bounding the memory used by graph 5."""
    if type(chunk_frames) is not int or chunk_frames <= 0:
        raise ValueError("chunk_frames must be a positive integer")
    mel = _features(mel)
    # Back-projecting the four subbands through the three upsamplers and
    # residual stacks gives input frames [i-27, i+3] for output frame i.
    for start in range(0, len(mel), chunk_frames):
        end = min(start + chunk_frames, len(mel))
        # Include the preceding frame for the first filtered sample.
        left = max(0, start - 28)
        # Keep the first upsampler aligned with four-frame groups. Include
        # a complete group after the look-ahead at internal boundaries.
        left -= left % 4
        pcm = vocode(data, networks, mel[left:end + 6])
        yield pcm[(start - left) * 320:(end - left) * 320].copy()


if __name__ == "__main__":
    from sogou_backend import parse_backend

    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("model", type=Path)
    parser.add_argument("mel", type=Path, help="input float [frames,80] .npy file")
    parser.add_argument("pcm", type=Path, help="output mono float .npy file")
    args = parser.parse_args()
    source = args.model.read_bytes()
    pcm = vocode(source, parse_backend(source), np.load(args.mel, allow_pickle=False))
    np.save(args.pcm, pcm)
    print(f"samples={len(pcm)} peak={np.max(np.abs(pcm)):.6g} rms={np.sqrt((pcm**2).mean()):.6g}")
