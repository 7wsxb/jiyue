"""Read the two local VoiceAI 3.0 graph exports. No SDK or network at runtime."""

from dataclasses import dataclass
from pathlib import Path
import hashlib
import json
import math

import numpy as np

from catalog import LOCAL

EXPORTS = LOCAL / "模型导出/voiceai-3.0"
DIGESTS = json.loads(Path(__file__).with_name("tx_exports.json").read_text())
VOICES = {"shixiong": 100001, "shimei": 100002}
STAGES = {"encdp": (407, 466), "flowdec": (260, 332)}


@dataclass
class Layer:
    op: object
    index: int
    inputs: tuple
    outputs: tuple
    params: dict
    weights: tuple


def _scalar(value):
    try:
        return int(value)
    except ValueError:
        result = float(value)
        if not math.isfinite(result):
            raise ValueError("nonfinite graph attribute")
        return result


def _attributes(text):
    params = {}
    for pair in text.split():
        key, value = pair.split("=")
        key = int(key)
        if key <= -23300:
            key = -key - 23300
            size, *items = value.split(",")
            if int(size) != len(items):
                raise ValueError("array length mismatch")
            value = tuple(map(_scalar, items))
        else:
            value = _scalar(value)
        if key in params:
            raise ValueError("duplicate graph attribute")
        params[key] = value
    return params


def parse(param, data, stage):
    lines = param.decode("ascii").splitlines()
    num_layers, num_blobs = STAGES[stage]
    if len(lines) != num_layers + 2 or lines[0] != "7767517" or tuple(map(int, lines[1].split())) != (num_layers, num_blobs):
        raise ValueError("wrong VoiceAI graph")
    # A 32-byte prefix and a 73-byte trailer surround the exact tensor region.
    pos = 32
    end = len(data) - 73

    def read(count, half=False):
        nonlocal pos
        width = 2 if half else 4
        if not isinstance(count, int) or count < 1 or count*width + (4 if half else 0) > end-pos:
            raise ValueError(f"invalid tensor extent at {pos}")
        if half:
            if data[pos:pos+4] != b'Gk0\x01':
                raise ValueError(f"missing fp16 tensor tag at layer {i}, offset {pos}")
            pos += 4
        result = np.frombuffer(data, "<f2" if half else "<f4", count, pos).astype(np.float32, copy=False)
        pos += count * width
        if pos > end or not np.isfinite(result).all():
            raise ValueError(f"bad weights at layer {i}")
        return result

    graph = []
    next_blob = 0
    attr_position = 0x2c2b
    for i, line in enumerate(lines[2:]):
        op, layer, nin, nout, *items = line.split()
        if layer != f"LiteAV_layer_name_{i}":
            raise ValueError("invalid layer sequence")
        if op.startswith("LiteAV_operator_type_"):
            op = int(op.split("_")[-1])
        else:
            op = op.split(".")[-1]
        nin, nout = int(nin), int(nout)
        count = nin + nout
        if not (0 <= nin <= 2 and 1 <= nout <= 4 and count <= len(items)):
            raise ValueError("invalid layer arity")
        blobs = tuple(int(name.removeprefix('LiteAV_blob_name_')) for name in items[:count])
        inputs, outputs = blobs[:nin], blobs[nin:]
        if any(x < 0 or x >= next_blob for x in inputs) or outputs != tuple(range(next_blob, next_blob+nout)):
            raise ValueError("invalid graph wiring")
        next_blob += nout
        p = {}
        if len(items) > count:
            size, encoded = items[count:]
            if size != f"={len(encoded)}" or len(encoded) % 4:
                raise ValueError("invalid parameter length")
            words = (int(encoded[k:k+4], 16) for k in range(0, len(encoded), 4))
            text = "".join(chr(value ^ (attr_position + j)) for j, value in enumerate(words))
            attr_position += len(text)
            p = _attributes(text)
        weights = ()
        if op == 12:
            weights = (read(p[3], True),)
        elif op in (8, 81, 83):
            weights = (read(p[6], True),)
            if p[5]:
                weights += (read(p[0]),)
        elif op == 76:
            weights = (read(p[0]), read(p[0]))
        elif op == 19:
            weights = (read(math.prod(p.values())),)
        graph.append(Layer(op, i, inputs, outputs, p, weights))
    if next_blob != num_blobs or pos != end:
        raise ValueError(f"graph and weights do not match ({next_blob} blobs, {end-pos} bytes remaining)")
    return graph


def load(voice, quality, stage, root=EXPORTS):
    if voice not in VOICES or quality not in ("16k", "22k") or stage not in STAGES:
        raise ValueError("unknown graph")
    base = Path(root) / voice / f"{stage}_{quality}.ncnn"

    def verified(suffix):
        path = Path(str(base) + suffix)
        data = path.read_bytes()
        if hashlib.sha256(data).hexdigest() != DIGESTS[path.relative_to(root).as_posix()]:
            raise ValueError(f"unexpected {voice} model export: {path.name}")
        return data

    param, data = verified(".param"), verified(".bin")
    return parse(param, data, stage)
