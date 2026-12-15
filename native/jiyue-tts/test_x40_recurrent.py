"""Compare the independent NumPy DAT path with the mapped JYX1 C kernels."""

import ctypes as c
import math
import os
from pathlib import Path
import struct
import subprocess
import sys
import tempfile
import unittest
import zlib

import numpy as np

from catalog import DEFAULT_ROOT, HERE
from x40_convert import convert
from x40_features import duration_features, frame_features
from x40_front import phones_for_text
from x40_recurrent import SPEAKERS, _cell, _linear
from x40_reference import load_voice


class _View(c.Structure):
    _fields_ = [("payload", c.c_void_p), ("stats", c.POINTER(c.c_float)),
                ("scales", c.c_float * 2), ("cell_q", c.c_int)]


class X40MathTest(unittest.TestCase):
    def test_cell_gate_order_and_rounding(self):
        # Scalar calculation with distinct values for all four gates.
        for q_logits, q_gate, q_cell, gain in ((12, 14, 9, 1), (11, 7, 8, 4), (11, 7, 9, 4)):
            scale = 1 << q_gate
            logits = np.array([-1611, 954, 2652, -801], np.int32)
            grid = [(int(v) * gain >> (q_logits - 8)) / 256 for v in logits]
            i, f, o = [math.floor(float(np.float32(1 / (1 + math.exp(-v)))) * scale)
                       for v in grid[:3]]
            g = math.floor(math.tanh(grid[3]) * scale)
            state = (f * 239 // scale) + (i * g * (1 << q_cell) // (scale * scale))
            activated = math.floor(math.tanh((state >> (q_cell - 8)) / 256) * scale)
            hidden = (o * activated + scale // 2) // scale
            actual = _cell(logits, np.array([239], np.int16), q_logits, q_gate, q_cell, gain)
            self.assertEqual((int(actual[0][0]), int(actual[1][0])), (state, hidden))

    def test_signed_byte_accumulators_and_projection_gain(self):
        x = np.full(128, 127, np.int8)
        w = x.reshape(1, -1)
        lane = ((16 * 127 * 127 + 32768) % 65536) - 32768
        self.assertEqual(_linear(x, w, np.zeros(1), 7, 7, 11, 11)[0], lane)
        # Gain precedes truncation. Applying gain after truncation yields zero.
        y = _linear(np.array([-64], np.int8), np.array([[17]], np.int16),
                    np.array([-2], np.int16), 7, 11, 11, 7, narrow=True, gain=4)
        self.assertEqual(int(y[0]), -2)


class X40CParityTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        tmp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(tmp.cleanup)
        cls.dest = Path(tmp.name)
        convert(DEFAULT_ROOT, cls.dest)
        lib = cls.dest / "network.so"
        subprocess.run([os.environ.get("CC", "cc"), "-std=c11", "-O3", "-Wall", "-Wextra",
                        "-Werror", "-fPIC", "-dynamiclib" if sys.platform == "darwin" else "-shared",
                        "-I", str(cls.dest / "generated"), str(HERE / "x40_network.c"),
                        "-o", str(lib)], check=True)
        cls.lib = c.CDLL(str(lib))
        model, ptr, n = c.POINTER(_View), c.c_void_p, c.c_int
        cls.lib.xf_model_init.argtypes = [model, ptr, c.c_size_t, n]
        cls.lib.xf_duration.argtypes = [model, ptr, n, ptr]
        cls.lib.xf_acoustic.argtypes = [model, ptr, ptr, n, ptr]
        cls.lib.xf_acoustic_indexed.argtypes = [model, ptr, n, ptr, ptr, n, ptr]

    def test_original_speakers_and_partial_groups(self):
        binary = duration_features(*phones_for_text("你好，极阅！"))
        for number, name in enumerate(("xiaoyan", "xiaozhang", "yifei"), 50001):
            with self.subTest(voice=name):
                reference = load_voice(name)
                packed = (self.dest / "models" / (name + ".jyx")).read_bytes()
                body = packed[16:]
                self.assertEqual(struct.unpack_from("<4sIII", packed),
                                 (b"JYX1", number, len(body), zlib.crc32(body)))
                view = _View()
                self.assertEqual(self.lib.xf_model_init(view, body, len(body), SPEAKERS[name]), 0)
                np.testing.assert_array_equal(view.scales, reference.scales)
                np.testing.assert_array_equal(view.stats[:100], reference.stats.ravel())
                expected = reference.duration(binary, quantized=True)
                durations = np.empty_like(expected, order="C")
                self.assertEqual(self.lib.xf_duration(view, binary.ctypes.data, len(binary),
                                                      durations.ctypes.data), 0)
                np.testing.assert_array_equal(durations, expected)
                counts = np.maximum(1, (expected[:, 1:].astype(np.int32) + 128) >> 8)
                aux = np.concatenate([frame_features(s, *reference.scales) for s in counts])
                indices = np.repeat(np.arange(len(binary), dtype=np.int32), counts.sum(axis=1))
                frames = np.ascontiguousarray(binary[indices, :898])
                # Cover a full utterance including inter-phone frame groups,
                # then all possible final partial widths starting from reset.
                for n in (len(frames), 1, 2, 3, 4):
                    expected = reference.acoustic(frames[:n], aux[:n], quantized=True)
                    output = np.empty_like(expected, order="C")
                    self.assertEqual(self.lib.xf_acoustic(view, frames.ctypes.data, aux.ctypes.data,
                                                          n, output.ctypes.data), 0)
                    np.testing.assert_array_equal(output, expected)
                    output.fill(-32768)
                    self.assertEqual(self.lib.xf_acoustic_indexed(
                        view, binary.ctypes.data, len(binary), indices.ctypes.data,
                        aux.ctypes.data, n, output.ctypes.data), 0)
                    np.testing.assert_array_equal(output, expected)

    def test_invalid_inputs(self):
        body = (self.dest / "models/xiaoyan.jyx").read_bytes()[16:]
        view = _View()
        self.assertLess(self.lib.xf_model_init(view, body, len(body), 62320), 0)
        self.assertLess(self.lib.xf_model_init(view, body, len(body) - 1, 60020), 0)
        self.assertEqual(self.lib.xf_model_init(view, body, len(body), 60020), 0)
        binary = np.zeros(1009, np.uint8)
        aux = np.zeros(11, np.float32)
        output = np.zeros(50, np.int16)
        for index in (-1, 1):
            indices = np.array([index], np.int32)
            self.assertLess(self.lib.xf_acoustic_indexed(
                view, binary.ctypes.data, 1, indices.ctypes.data,
                aux.ctypes.data, 1, output.ctypes.data), 0)
        binary[0] = 2
        self.assertLess(self.lib.xf_duration(view, binary.ctypes.data, 1, output.ctypes.data), 0)
        binary[0] = 0
        for value in (np.nan, np.inf, -1, 2):
            aux[0] = value
            self.assertLess(self.lib.xf_acoustic(view, binary.ctypes.data, aux.ctypes.data,
                                                 1, output.ctypes.data), 0)


if __name__ == "__main__":
    unittest.main()
