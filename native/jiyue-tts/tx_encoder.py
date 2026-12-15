"""NumPy execution of the two original VoiceAI encoder/duration graphs."""
from math import erf

import numpy as np

from voiceai_graph import inverse_spline, relative_embeddings


def _conv(layer, x):
    p = layer.params
    w, b = layer.weights
    width, dilation, padding = p[1], p[2], p[4]
    n = x.shape[1]
    if padding:
        x = np.pad(x, ((0, 0), (padding, padding)))
    if layer.op == 83:
        kernel = w.reshape(p[0], width)
        y = sum(kernel[:, j:j+1] * x[:, j*dilation:j*dilation+n] for j in range(width))
    elif width == 1:
        y = w.reshape(p[0], -1) @ x
    else:
        kernel = w.reshape(p[0], -1, width).transpose(2, 0, 1).copy()
        y = sum(kernel[j] @ x[:, j*dilation:j*dilation+n] for j in range(width))
    y += b[:, None]
    return np.maximum(y, 0) if p.get(9) == 1 else y


def encode(graph, ids, noise):
    """Return mean, log dispersion, log duration and auxiliary flow output."""
    ids = np.asarray(ids)
    if (ids.ndim != 1 or ids.dtype.kind not in 'iu' or not 0 < ids.size <= 512
            or ids.min() < 0 or ids.max() >= graph[1].params[1]
            or noise.shape != (2, ids.size) or not np.isfinite(noise).all()):
        raise ValueError("invalid VoiceAI encoder inputs")
    values = {}
    for layer in graph:
        p = layer.params
        op = layer.op
        args = [values.pop(i) for i in layer.inputs]
        x = args[0] if args else None
        if op == 16:
            y = ids if not layer.index else noise
        elif op == 12:
            y = layer.weights[0].reshape(p[1], p[0])[x]
        elif op == 19:
            y = layer.weights[0].reshape(tuple(p[k] for k in reversed(range(len(p)))))
        elif op == 33:
            y = (x,) * len(layer.outputs)
        elif op == 40:
            right = p[2] if p.get(1) else args[1]
            y = (np.add, np.subtract, np.multiply, np.divide)[p[0]](x, right)
        elif op == 47:
            y = np.ascontiguousarray(x.swapaxes(-1, -2))
        elif op == 27:
            y = x.reshape(tuple(p[k] for k in reversed(range(len(p)))))
        elif op == 87:
            y = x @ (args[1].swapaxes(-1, -2) if p.get(0) else args[1])
        elif op == 32:
            y = np.exp(x - x.max(axis=-1, keepdims=True))
            y /= y.sum(axis=-1, keepdims=True)
        elif op in (81, 83):
            y = _conv(layer, x)
        elif op == 76:
            w, b = layer.weights
            z = x - x.mean(axis=-1, keepdims=True)
            y = z / np.sqrt((z*z).mean(axis=-1, keepdims=True) + p[1]) * w + b
        elif op == 80:
            e = np.fromiter(map(erf, (x / np.sqrt(2.0)).flat), np.float32, x.size)
            y = .5 * x * (1 + e.reshape(x.shape))
        elif op == 31:
            y = (x[:p[0][0]], x[p[0][0]:])
        elif op == 5:
            y = np.concatenate(args, axis=p[0])
        elif op == "Flip":
            y = np.flip(x, p[0])
        elif op in ("relative_embeddings_k_module", "relative_embeddings_v_module"):
            y = relative_embeddings(x, inverse=op == "relative_embeddings_v_module")
        elif op == "piecewise_rational_quadratic_transform_module":
            y = inverse_spline(x[0], args[1][0])[None, :]
        else:
            raise ValueError(f"Unsupported layer {layer.index}: {op}")
        outputs = y if isinstance(y, tuple) else (y,)
        if len(outputs) != len(layer.outputs):
            raise ValueError("invalid encoder graph output count")
        values.update(zip(layer.outputs, outputs))
    if list(values) != [259, 260, 464, 465] or not all(np.isfinite(v).all() for v in values.values()):
        raise ValueError("invalid encoder result")
    return tuple(values.values())
