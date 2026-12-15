"""Experimental NumPy inference for the 133-layer MelGAN graph in Sogou backends.

Input is a time-major array of acoustic features in the model's own scale.
This component does not infer features from text or normalize reference audio.
"""
import argparse
from pathlib import Path

import numpy as np


def _convolve(x, weight, params, channels):
    kernel, stride, left, right, dilation, groups, _ = params
    if (stride, left, right) != (1, 0, 0):
        raise ValueError("unexpected MelGAN convolution geometry")
    n = len(x) - (kernel - 1) * dilation
    if n <= 0:
        raise ValueError("convolution exceeds available frames")
    inputs = x.shape[1] // groups
    outputs = channels // groups
    taps = weight.reshape(groups, outputs, inputs, kernel)
    y = np.zeros((n, channels), dtype=np.float32)
    for group in range(groups):
        src = x[:, group * inputs:(group + 1) * inputs]
        dst = y[:, group * outputs:(group + 1) * outputs]
        for k in range(kernel):
            start = k * dilation
            dst += src[start:start + n] @ np.ascontiguousarray(taps[group, :, :, k].T)
    return y


def _upsample(x, weight, params, channels):
    kernel, stride, left, right, extra, dilation, groups, _ = params
    if (left, right, extra, dilation, groups) != (0, 0, 0, 1, 1):
        raise ValueError("unexpected MelGAN transposed convolution geometry")
    # An input frame contributes one kernel to each output channel.
    patches = (x @ weight.reshape(x.shape[1], -1)).reshape(len(x), channels, kernel)
    y = np.zeros(((len(x) - 1) * stride + kernel, channels), dtype=np.float32)
    for k in range(kernel):
        y[k:k + len(x) * stride:stride] += patches[:, :, k]
    return y


def _features(mel):
    x = np.asarray(mel, dtype=np.float32)
    if x.ndim != 2 or x.shape[1] != 80 or len(x) == 0 or not np.isfinite(x).all():
        raise ValueError("expected a finite non-empty [frames, 80] mel array")
    return x


def vocode(data, networks, mel):
    """Run graph 5, returning 320 floating-point samples per input frame."""
    x = _features(mel)
    frames = len(x)
    saved = {}
    for layer in networks[4]:
        op, p, width = layer["op"], layer["params"], layer["output"]
        if op == 0x1103 and p[2:] == [0, 0]:
            x = np.pad(x, ((p[0], p[1]), (0, 0)))
        elif op in (0x1000, 0x1001):
            weights = [np.frombuffer(data, dtype=t["dtype"], count=t["count"], offset=t["offset"])
                       for t in layer["tensors"]]
            apply = _convolve if op == 0x1000 else _upsample
            x = apply(x, weights[0], p, width)
            if p[-1]:
                x += weights[1]
        elif op == 0x205:
            x = np.maximum(x, x * p[0])
        elif op == 0x1100:
            saved[p[0]] = x
        elif op == 0x1104 and p[1] == 0 and p[0].endswith(":") and p[0][:-1].isdigit():
            x = x[int(p[0][:-1]):]
        elif op == 0x1101 and p[1:] in ([], [1]):
            skip = saved.pop(p[0])
            x = np.concatenate((skip, x), axis=1) if p[1:] else skip
        elif op == 0x408 and p == [1.0, 1.0]:
            x = x[:, :width] + x[:, width:]
        else:
            raise ValueError(f"unsupported MelGAN operation {op:#x} at {layer['offset']}")
        if x.shape[1] != width:
            raise ValueError(f"unexpected MelGAN output width at {layer['offset']}")
    if saved or x.shape != (frames * 80, 4) or not np.isfinite(x).all():
        raise ValueError("invalid MelGAN output")
    return x.reshape(-1)


def vocode_chunks(data, networks, mel, chunk_frames=32):
    """Yield contiguous PCM blocks, bounding the memory used by graph 5."""
    if type(chunk_frames) is not int or chunk_frames <= 0:
        raise ValueError("chunk_frames must be a positive integer")
    mel = _features(mel)
    # Back-projecting the four subbands through the three upsamplers and
    # residual stacks gives input frames [i-27, i+3] for output frame i.
    for start in range(0, len(mel), chunk_frames):
        end = min(start + chunk_frames, len(mel))
        left = max(0, start - 27)
        pcm = vocode(data, networks, mel[left:end + 3])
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
