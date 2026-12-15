"""Compare native streaming PCM against whole-utterance graph evaluation."""

import ctypes as ct
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

import numpy as np

from tx_decoder import decode
from catalog import BUILD
from tx_model import VOICES, load


FP = ct.POINTER(ct.c_float)
Emitter = ct.CFUNCTYPE(ct.c_int, ct.c_void_p, FP, ct.c_int)


class Weights(ct.Structure):
    _fields_ = [("w", FP), ("b", FP)]


def ptr(array):
    return array.ctypes.data_as(FP)


def native_layers(graph):
    layers = (Weights * len(graph))()
    arrays = []
    for layer in graph:
        if layer.weights:
            w = layer.weights[0].reshape(layer.params[0], -1, layer.params[1])
            arrays.append(w.transpose(2, 1, 0).copy())
            layers[layer.index].w = ptr(arrays[-1])
            if len(layer.weights) == 2:
                layers[layer.index].b = ptr(layer.weights[1])
    layers.storage = (arrays, graph)
    return layers


class VoiceAiDecoder(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        tmp = tempfile.TemporaryDirectory(dir=BUILD)
        cls.addClassCleanup(tmp.cleanup)
        darwin = sys.platform == "darwin"
        library = Path(tmp.name) / ("decoder.dylib" if darwin else "decoder.so")
        subprocess.run([os.environ.get("CC", "cc"), "-std=c11", "-O3", "-Wall", "-Wextra",
                        "-Werror", "-fPIC", "-dynamiclib" if darwin else "-shared",
                        str(Path(__file__).with_name("tx_decoder.c")), "-lm", "-o", str(library)],
                       check=True)
        cls.lib = ct.CDLL(str(library))
        cls.lib.tx_decode.argtypes = [ct.POINTER(Weights), FP, ct.c_int, FP]
        cls.lib.tx_decode_stream.argtypes = [ct.POINTER(Weights), FP, ct.c_int, Emitter, ct.c_void_p]

    def test_streaming_both_voices(self):
        latent = np.random.default_rng(451).normal(size=(96, 145)).astype(np.float32)
        for voice in VOICES:
            with self.subTest(voice=voice):
                graph = load(voice, "16k", "flowdec")
                layers = native_layers(graph)
                expected = decode(graph, latent)
                blocks = []

                @Emitter
                def emit(_, pcm, count):
                    blocks.append(np.ctypeslib.as_array(pcm, shape=(count,)).copy())
                    return 0

                self.assertEqual(self.lib.tx_decode_stream(layers, ptr(latent), 145, emit, None), 0)
                self.assertEqual([x.size for x in blocks], [4096, 16384, 16384, 256])
                actual = np.concatenate(blocks)
                np.testing.assert_allclose(actual, expected, atol=1e-4)
                self.assertLess(np.std(actual - expected), 1e-5)

    def test_short_inputs_and_cancellation(self):
        graph = load("shixiong", "16k", "flowdec")
        layers = native_layers(graph)
        for n in (1, 16, 17):
            latent = np.zeros((96, n), np.float32)
            pcm = np.full(n*256, np.nan, np.float32)
            self.assertEqual(self.lib.tx_decode(layers, ptr(latent), n, ptr(pcm)), 0)
            np.testing.assert_allclose(pcm, decode(graph, latent), atol=1e-4)

        calls = []

        @Emitter
        def cancel(user, _, count):
            calls.append((user, count))
            return -17

        self.assertEqual(self.lib.tx_decode_stream(layers, ptr(latent), n, cancel, 134), -17)
        self.assertEqual(calls, [(134, 4096)])

    def test_reject_invalid_input(self):
        graph = load("shimei", "16k", "flowdec")
        layers = native_layers(graph)
        latent, pcm = np.zeros((96, 1), np.float32), np.zeros(256, np.float32)
        for n in (0, -1, 2**31 - 1):
            self.assertNotEqual(self.lib.tx_decode(layers, ptr(latent), n, ptr(pcm)), 0)
        for value in (np.nan, np.inf):
            latent[0, 0] = value
            self.assertNotEqual(self.lib.tx_decode(layers, ptr(latent), 1, ptr(pcm)), 0)
            with self.assertRaises(ValueError):
                decode(graph, latent)
        latent.fill(0)
        layers[175].w = None
        self.assertNotEqual(self.lib.tx_decode(layers, ptr(latent), 1, ptr(pcm)), 0)
        with self.assertRaises(ValueError):
            decode(graph, np.zeros((192, 1), np.float32))

    def test_22k_reference(self):
        latent = np.random.default_rng(157).normal(size=(192, 8)).astype(np.float32)
        for voice in VOICES:
            with self.subTest(voice=voice):
                pcm = decode(load(voice, "22k", "flowdec"), latent)
                self.assertEqual(pcm.shape, (8 * 256,))
                self.assertEqual(pcm.dtype, np.float32)
                self.assertGreater(np.std(pcm), 1e-4)
                self.assertLessEqual(np.max(np.abs(pcm)), 1)


if __name__ == "__main__":
    unittest.main()
