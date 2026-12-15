"""Experimental independent NumPy inference for the supplied X40 v2.3 DATs.

Inputs are already encoded labels. Each call starts a new sequence at zero
state. The feature order, trailing frame padding and network outputs have not
been compared against a reference synthesis. No vendor code is loaded.
"""

from dataclasses import dataclass
import struct

import numpy as np

from ifly_x40 import _body, _dat


# Internal model IDs differ from the external reader catalog IDs.
SPEAKERS = {"xiaoyan": 60020, "xiaozhang": 65570, "yifei": 62320}


# DAT directory dimensions, before accounting for dense output-major storage.
_DURATION = ((512, 1024), (512, 1), (256, 32), (32, 1),
             (512, 1024), (256, 1024), (1024, 1),
             (256, 1024), (256, 1024), (1024, 1))
_ACOUSTIC = ((256, 3616), (64, 256), (256, 1), (128, 224), (224, 1), (224, 224),
             (256, 512), (128, 512), (512, 1),
             (128, 512), (128, 512), (512, 1),
             (128, 512), (128, 512), (512, 1), (1, 100))


def _tables():
    # The activation grids are sampled at Q8 (sigmoid, tanh) and Q10 (ELU).
    # Build them from the functions, so the conversion needs only the DAT.
    x = np.arange(-4096, 4097) / 256.0
    sigmoid = ((1 / (1 + np.exp(-x))).astype(np.float32) * (1 << 30)).astype(np.int32)
    tanh = (np.tanh(x) * (1 << 30)).astype(np.int32)
    sigmoid[[0, -1]] = 0, 1 << 30
    tanh[[0, -1]] = -(1 << 30), 1 << 30
    elu = np.rint(np.expm1(np.arange(7808) / 1024.0 - 7.6246) * 32768).astype(np.int32)
    return sigmoid, tanh, elu


_SIGMOID, _TANH, _ELU = _tables()


def _activation(table, values, q_in, q_out, gain=1):
    index = ((values.astype(np.int32) * gain) >> (q_in - 8)) + 4096
    return table[index.clip(0, 8192)] >> (30 - q_out)


def _elu(values, q_in):
    x = values.astype(np.int32) << (10 - q_in)
    return np.where(x < 0, _ELU[(x + 7808).clip(0, 7807)] >> 5, x).astype(np.int16)


def _linear(x, weight, bias, q_x, q_weight, q_bias, q_out, *, narrow=False, gain=1):
    # For byte-by-byte products the eight lanes accumulate independently in
    # int16 before a widened reduction. The other kernels accumulate in int32.
    if x.dtype == weight.dtype == np.int8:
        lanes = np.einsum("oki,ki->oi", weight.reshape(len(weight), -1, 8),
                          x.reshape(-1, 8), dtype=np.int16)
        dot = lanes.sum(axis=1, dtype=np.int32)
    else:
        dot = weight @ x.astype(np.int32)
    # The float-to-integer conversion truncates toward zero after bias addition.
    dot = dot.astype(np.float32)
    y = (dot * (2.0 ** (q_bias - q_weight - q_x)) + bias.astype(np.float32))
    y *= gain * (2.0 ** (q_out - q_bias))
    if narrow:
        return y.clip(-32768, 32767).astype(np.int16)
    return y.astype(np.int32)


def _cell(logits, previous, q_logits, q_gate, q_cell, gain):
    # Four consecutive blocks, input, forget, output and candidate.
    width = previous.size
    i, f, o = _activation(_SIGMOID, logits[:3*width], q_logits, q_gate, gain).reshape(3, width)
    g = _activation(_TANH, logits[3*width:], q_logits, q_gate, gain)
    # Products are shifted separately, so their low bits cannot carry across.
    c = ((f * previous >> q_gate) + (i * g >> (2 * q_gate - q_cell))).astype(np.int16)
    h = (o * _activation(_TANH, c, q_cell, q_gate) + (1 << (q_gate - 1))) >> q_gate
    h = h.clip(-128, 127).astype(np.int8) if q_gate == 7 else h.astype(np.int16)
    return c, h


@dataclass
class _Network:
    tensors: tuple
    q: tuple
    cells: tuple
    gain: int
    out_q: int

    @classmethod
    def read(cls, section, blocks, acoustic):
        shapes = _ACOUSTIC if acoustic else _DURATION
        layers = 3 if acoustic else 2
        ops = struct.unpack_from(f"<{layers + 2}I", section, 0xd8)
        flags = bytes(section[0x104:0x108])
        cells = tuple(section[0xb7:0xb7 + layers])
        if (tuple(section[0xc8:0xca]) != (layers, 2) or ops != (1,) + (2,) * layers + (1,)
                or flags != bytes((0, acoustic, acoustic, 1))
                or tuple(section[0xb4:0xb7]) != (7, 10, 7 if acoustic else 8)
                or len(set(cells)) != 1 or cells[0] not in (8, 9)):
            raise ValueError("Unsupported X40 network configuration")
        q = tuple(section[0xa0:0xa0 + len(blocks)])
        expected_q = ((11, 11, 8, 11, 11, 11, 7, 6, 11, 7, 7, 11, 7, 7, 11, 1)
                      if acoustic else (12, 10, 9, 9, 12, 12, 12, 12, 12, 12))
        if q != expected_q or section[0xb7 + layers] != 4:
            raise ValueError("Unsupported X40 fixed point parameters")
        tensors = []
        for i, ((rows, cols), block) in enumerate(zip(shapes, blocks)):
            is_byte = acoustic and i in (6, 7, 9, 10, 12, 13)
            dtype = np.dtype("<f4" if i == 15 else "i1" if is_byte else "<i2")
            if block["shape"] != [rows, cols] or block["element_bytes"] != dtype.itemsize:
                raise ValueError(f"Unexpected X40 tensor {i}")
            offset = 1024 + struct.unpack_from("<I", section, 4 * i)[0]
            values = np.frombuffer(section, dtype, rows * cols, offset)
            if i == 15:
                values = values.reshape(2, 50)
            elif cols > 1:
                # Tensor 0 is indexed by sparse feature. All other matrices
                # store the input weights of each output unit consecutively.
                values = values.reshape(cols, rows)
            tensors.append(values)
        return cls(tuple(tensors), q, cells, section[0xb7 + layers] if acoustic else 1,
                   section[0xb6])

    def decode(self, binary, continuous=None):
        acoustic = continuous is not None
        first = 6 if acoustic else 4
        width = 128 if acoustic else 256
        q_gate = 7 if acoustic else 14
        weights, q = self.tensors, self.q
        bias = 2 if acoustic else 1
        output = 3 if acoustic else 2
        cell = [np.zeros(width, np.int16) for _ in self.cells]
        hidden = [np.zeros(width, np.int8 if acoustic else np.int16) for _ in self.cells]
        previous = np.zeros(weights[output + 1].size, np.int16)
        result = np.empty((len(binary), previous.size), np.int16)
        for t, features in enumerate(binary):
            rows = weights[0][np.flatnonzero(features)]
            sparse = rows.sum(axis=0, dtype=np.int32)
            projected = (sparse * (2.0 ** (q[bias] - q[0])) + weights[bias]).astype(np.int16)
            if acoustic:
                projected = _linear(continuous[t], weights[1], projected, 6, q[1],
                                    q[bias], q[bias], narrow=True)
            x = _elu(projected, q[bias])
            for layer, q_cell in enumerate(self.cells):
                k = first + layer * 3
                q_logits = q[k + 2]
                a = _linear(x, weights[k], weights[k + 2], q_gate if layer else 10,
                            q[k], q_logits, q_logits, narrow=acoustic)
                a = _linear(hidden[layer], weights[k + 1], a, q_gate, q[k + 1],
                            q_logits, q_logits, narrow=acoustic)
                cell[layer], x = _cell(a, cell[layer], q_logits, q_gate, q_cell, self.gain)
                hidden[layer] = x
            # The acoustic gain applies to the final biased projection too,
            # before quantization and before adding the previous output.
            y = _linear(x, weights[output], weights[output + 1], q_gate, q[output],
                        q[output + 1], self.out_q, narrow=acoustic, gain=self.gain)
            if acoustic:
                y = _linear(previous, weights[5], y, self.out_q, q[5], self.out_q, self.out_q)
            result[t] = y.astype(np.int16)
            previous = result[t]
        return result


def _binary(features, width):
    array = np.asarray(features)
    if array.ndim != 2 or array.shape[1] != width or not np.all((array == 0) | (array == 1)):
        raise ValueError(f"Expected a binary [N, {width}] matrix")
    return array


@dataclass
class X40Model:
    speaker_id: int
    _duration: _Network
    _acoustic: _Network
    scales: tuple

    @classmethod
    def from_dat(cls, source, speaker_id):
        """Load an original DAT byte string, checking the companion IRF speaker ID."""
        layout = _dat(source, speaker_id)
        data = _body(source, False)
        duration, acoustic = layout["sections"]
        start = 1024 + duration["bytes"]
        scales = struct.unpack_from("<ff", data, start + 0xcc)
        model = cls(speaker_id, _Network.read(data[1024:start], duration["blocks"], False),
                    _Network.read(data[start:], acoustic["blocks"], True), scales)
        if (not np.isfinite(model.stats).all() or np.any(model.stats[1] <= 0)
                or not all(0 < s < 1 for s in scales)):
            raise ValueError("Invalid X40 normalization parameters")
        return model

    @property
    def stats(self):
        """The 50 means and 50 inverse standard deviations stored in DAT tensor 15."""
        return self._acoustic.tensors[15]

    def duration(self, binary, *, quantized=False):
        """Predict total and five state durations per phone, optionally raw Q8."""
        y = self._duration.decode(_binary(binary, 1009))[:, :6]
        return y if quantized else y.astype(np.float32) / (1 << self._duration.out_q)

    def acoustic(self, binary, continuous, *, quantized=False):
        """Return normalized [frames,50] parameters, optionally raw Q7.

        Group successive frames in fours, zero-fill the final partial group and
        discard any corresponding output padding.
        """
        binary = _binary(binary, 898)
        dense = np.asarray(continuous, np.float32)
        if (dense.shape != (len(binary), 11) or not np.isfinite(dense).all()
                or np.any(dense < 0) or np.any(dense * 64 + 0.5 >= 128)):
            raise ValueError("Expected nonnegative Q6-compatible [frames,11] features")
        count = len(binary)
        groups = (count + 3) // 4
        sparse = np.zeros((groups * 4, 898), np.uint8)
        sparse[:count] = binary
        auxiliary = np.zeros((groups, 64), np.int8)
        flat = np.zeros((groups * 4, 11), np.int8)
        flat[:count] = (dense * 64 + 0.5).astype(np.int8)
        auxiliary[:, :44] = flat.reshape(groups, 44)
        raw = self._acoustic.decode(sparse.reshape(groups, 3592), auxiliary)
        y = raw[:, :200].reshape(groups * 4, 50)[:count]
        return y if quantized else y.astype(np.float32) / (1 << self._acoustic.out_q)
