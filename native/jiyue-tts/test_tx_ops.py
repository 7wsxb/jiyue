"""Check native VoiceAI 16 kHz operators against independent NumPy tensors."""
import ctypes as ct
from dataclasses import replace
import os
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest

import numpy as np

from catalog import BUILD
from voiceai_graph import (SPEAKERS, encoder_inputs, flip, inverse_spline, load_profile,
                           path_attention, relative_embeddings)


F, I = ct.c_float, ct.c_int
FP, IP = ct.POINTER(F), ct.POINTER(I)


def ptr(x):
    return x.ctypes.data_as(FP)


class NativeVoiceAiOperators(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        folder = BUILD / "voiceai"
        folder.mkdir(parents=True, exist_ok=True)
        tmp = TemporaryDirectory(dir=folder)
        cls.addClassCleanup(tmp.cleanup)
        darwin = sys.platform == "darwin"
        lib = Path(tmp.name) / ("ops.dylib" if darwin else "ops.so")
        subprocess.run([os.environ.get("CC", "cc"), "-std=c11", "-O3", "-Werror",
                        "-Wall", "-Wextra", "-fPIC", "-dynamiclib" if darwin else "-shared",
                        str(Path(__file__).with_name("tx_ops.c")), "-lm", "-o", str(lib)], check=True)
        cls.c = ct.CDLL(str(lib))
        cls.c.tx_flip.argtypes = [FP, FP, IP, I, IP, I]
        cls.c.tx_relative_embeddings.argtypes = [FP, FP, I, I, I]
        cls.c.tx_inverse_spline.argtypes = [FP, FP, FP, I]
        cls.c.tx_encoder_noise.argtypes = [FP, I, F]
        cls.c.tx_path_attention.argtypes = [FP, FP, FP, I, F, F, F, I, ct.POINTER(FP), IP]
        cls.libc = ct.CDLL(None)
        cls.libc.free.argtypes = [ct.c_void_p]
        cls.libc.free.restype = None

    def test_flip_copy_and_in_place(self):
        for shape, axes in [((4,), ()), ((2, 11), (0,)), ((96, 3), (-2, 0)),
                            ((3, 4, 2), (0, 2, -1)), ((3, 2, 5, 4), (0, -2, -3))]:
            x = np.arange(np.prod(shape), dtype=np.float32).reshape(shape)
            dims, axis = (I * len(shape))(*shape), (I * len(axes))(*axes)
            expected = flip(x, axes)
            for out in (np.empty_like(x), x):
                self.assertEqual(self.c.tx_flip(ptr(x), ptr(out), dims, x.ndim, axis, len(axis)), 1)
                np.testing.assert_array_equal(out, expected)

    def test_local_attention_edges(self):
        for n in (1, 2, 4, 5, 9, 37):
            for inverse in (False, True):
                shape = (2, 3, n, n if inverse else 9)
                x = np.arange(np.prod(shape), dtype=np.float32).reshape(shape) + 1
                expected = relative_embeddings(x, inverse=inverse)
                out = np.full_like(expected, np.nan)
                self.assertEqual(self.c.tx_relative_embeddings(ptr(x), ptr(out), 6, n, inverse), 1)
                np.testing.assert_array_equal(out, expected)

    def test_inverse_spline(self):
        rng = np.random.default_rng(214)
        y = np.linspace(-6, 6, 1201, dtype=np.float32)
        for scale in (0, 1, 30, 100):
            p = (scale * rng.normal(size=(len(y), 29))).astype(np.float32)
            actual = np.empty_like(y)
            self.assertEqual(self.c.tx_inverse_spline(ptr(p), ptr(y), ptr(actual), y.size), 1)
            np.testing.assert_allclose(actual, inverse_spline(p, y), atol=1e-6, rtol=1e-6)
            np.testing.assert_array_equal(actual[np.abs(y) >= 5], y[np.abs(y) >= 5])
        p[0, 19] = np.inf
        self.assertEqual(self.c.tx_inverse_spline(ptr(p), ptr(y), ptr(actual), y.size), 0)
        p[0, 19], y[-1] = 0, np.nan
        self.assertEqual(self.c.tx_inverse_spline(ptr(p), ptr(y), ptr(actual), y.size), 0)

    def test_encoder_noise_layout_and_reset(self):
        tokens = ["^", "n", "$"] * 47
        for scale in (0, 1, .8, 1):
            profile = replace(load_profile("shixiong", "16k"), noise_w=scale)
            _, expected = encoder_inputs(profile, tokens)
            actual = np.full_like(expected, np.nan)
            self.assertEqual(self.c.tx_encoder_noise(ptr(actual), len(tokens), scale), 1)
            np.testing.assert_allclose(actual, expected, atol=5e-7, rtol=1e-6)

    def _run_path(self, profile, mean, scale, logw, speed=1, budget=8192, with_durations=True):
        n = len(logw)
        latent = FP()
        durations = np.empty(n, np.int32) if with_durations else None
        frames = self.c.tx_path_attention(ptr(mean), ptr(scale), ptr(logw), n, speed,
                                          profile.length_scale, profile.noise_scale, budget,
                                          ct.byref(latent), durations.ctypes.data_as(IP)
                                          if with_durations else None)
        if not frames:
            self.assertFalse(latent)
            return None
        try:
            pcm_input = np.ctypeslib.as_array(latent, shape=(96, frames)).copy()
            return pcm_input, durations
        finally:
            self.libc.free(latent)

    def test_both_voices_duration_speed_and_frame_order(self):
        rng = np.random.default_rng(274)
        mean, scale = rng.normal(size=(2, 96, 17)).astype(np.float32)
        logw = np.linspace(-2, 2, 17, dtype=np.float32)
        for voice in SPEAKERS:
            base = load_profile(voice, "16k")
            for profile, speed in [(base, 1), (base, 1.6), (replace(base, noise_scale=0), .8),
                                   (replace(base, length_scale=1.25), 1.2)]:
                expected, d = path_attention(profile, mean, scale, logw, speed)
                actual, durations = self._run_path(profile, mean, scale, logw, speed)
                np.testing.assert_array_equal(durations, d)
                np.testing.assert_allclose(actual, expected, atol=5e-6, rtol=2e-6)
                repeated, _ = self._run_path(profile, mean, scale, logw, speed, with_durations=False)
                np.testing.assert_array_equal(repeated, actual)

    def test_clamping_and_frame_limits(self):
        profile = load_profile("shimei", "16k")
        mean = np.zeros((96, 3), np.float32)
        logw = np.log(np.array([.01, 1.5, 3.5], np.float32))
        self.assertIsNone(self._run_path(profile, mean, mean, logw, budget=6))
        for sign in (-1, 1):
            near = self._run_path(profile, mean, mean + sign * 10, logw, budget=7)
            far = self._run_path(profile, mean, mean + sign * 100, logw)
            np.testing.assert_array_equal(near[0], far[0])
            np.testing.assert_array_equal(near[1], [1, 2, 4])
        for bad in (0, -1, np.nan, np.inf):
            self.assertIsNone(self._run_path(profile, mean, mean, logw, speed=bad))
            self.assertIsNone(self._run_path(replace(profile, length_scale=bad), mean, mean, logw))
        for bad in (np.nan, np.inf, -np.inf, 1e5):
            self.assertIsNone(self._run_path(profile, mean, mean, np.full_like(logw, bad)))
        for noise in (0, .667):
            invalid = mean.copy()
            invalid[-1, -1] = np.nan
            p = replace(profile, noise_scale=noise)
            self.assertIsNone(self._run_path(p, invalid, mean, logw, with_durations=False))
            self.assertIsNone(self._run_path(p, mean, invalid, logw))

    def test_bad_dimensions_and_overflow(self):
        x, out = (F * 9)(), (F * 9)()
        huge = 2**31 - 1
        for shape, axis in [([1], 1), ([1], -2), ([0], 0), ([huge, 2], 1), ([1] * 5, 0)]:
            dims, axes = (I * len(shape))(*shape), (I * 1)(axis)
            self.assertEqual(self.c.tx_flip(x, out, dims, len(shape), axes, 1), 0)
        for batch, n, inv in [(1, 0, 0), (0, 1, 1), (1, 1, 2), (huge, huge, 0)]:
            self.assertEqual(self.c.tx_relative_embeddings(x, out, batch, n, inv), 0)
        for scale in (-1, np.inf, np.nan):
            self.assertEqual(self.c.tx_encoder_noise(out, 1, scale), 0)
        self.assertEqual(self.c.tx_encoder_noise(out, huge, 0), 0)
        self.assertEqual(self.c.tx_inverse_spline(x, x, out, huge), 0)


if __name__ == "__main__":
    unittest.main()
