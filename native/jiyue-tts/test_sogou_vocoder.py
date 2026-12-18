"""Check the local Sogou decoder, tempo interpolation and MelGAN output."""
import ctypes as ct
import hashlib
import os
from pathlib import Path
import struct
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest

import numpy as np

from catalog import BUILD, DEFAULT_ROOT
from sg_convert import pack
from sogou_backend import parse_backend
from sogou_decoder import _batches, _gru, _quantize, _resample_mel, decode
from sogou_encoder import encode
from sogou_vocoder import vocode, vocode_chunks


MODELS = DEFAULT_ROOT / "搜狗" / "音色模型"


class VocoderTest(unittest.TestCase):
    def test_acoustic_graphs_against_arm64(self):
        # Feed exactly the same labels as in the Yunlong ARM64 capture,
        # independent of the tokenizer. sil n3 i3 - sh1 uo1 / sil
        data = next(MODELS.glob("*/yunlong.backend.bin")).read_bytes()
        graphs = parse_backend(data)
        labels = np.zeros((8, 235), np.float32)
        labels[np.arange(8), [3, 39, 21, 222, 48, 60, 225, 3]] = 1
        labels[np.arange(8), 226 + np.array([0, 3, 3, 0, 1, 1, 7, 0])] = 1
        states, duration = encode(data, graphs, labels, [0, 1, 1, 0, 1, 1, 0, 0])
        mel = decode(data, graphs, states, duration)
        self.assertEqual(mel.shape, (37, 80))
        # libsgtts.so 0x27e374 with one final call (-1), then with calls
        # of 10, 10, 10 and 7 frames (+1..+4). Apply the 0x27dee8 filter.
        full = vocode(data, graphs, mel)
        streamed = vocode(data, graphs, mel, stream=True)
        self.assertEqual(full.shape, (37 * 320,))
        self.assertEqual(streamed.shape, (37 * 320 - 800,))
        for tensor, expected in (
                (states, "60c2da95ddecdacb17898681a0f1f75d387014f6ed9de07be75b12fdcd5aa3d4"),
                (duration, "aed760e864aaa490fbebce3596fb5995320bf11427206c7cf522f2881bdab2b2"),
                (mel, "748103583d327c213cba8356097cddca5a52325c35d1b37e5f59e1415397dde6"),
                (full, "2b39c4d37034623586905e525df82e7fb3b4a226292927e128e64559c24e429f"),
                (streamed, "4f99e1ccffb329ca4e05f1f45a9721ab089e6b23388d69e9b109d36acad5aea4")):
            self.assertEqual(hashlib.sha256(tensor.astype("<f4").tobytes()).hexdigest(), expected)

    def test_fixed_gru_against_arm64(self):
        # Captured from the two libsgtts.so FixedGru calls (0x274618),
        # using the original Yunlong weights and a fresh state for each layer.
        data = next(MODELS.glob("*/yunlong.backend.bin")).read_bytes()
        layers = parse_backend(data)[3]
        x = np.random.default_rng(20261218).standard_normal((17, 520)).astype(np.float32)
        for index, expected in (
                (2, "62b680d4d4632391c070e41c2dea82dd23497ff5647d3fc13605d29f0b540922"),
                (3, "44ec0c3841cde52548cc1c58909099f656a2ca2d53451d51ff1e9d4c02711078")):
            x = _gru(data, layers[index], x, [17])
            self.assertEqual(hashlib.sha256(x.astype("<f4").tobytes()).hexdigest(), expected)

    def test_fixed_gru_scaling_and_batch_boundaries(self):
        q, scale = _quantize(np.array([-127, -.5, 0, .5, 127], np.float32))
        self.assertEqual(scale, 1)
        np.testing.assert_array_equal(q, [-127, -1, 0, 1, 127])
        q, scale = _quantize(np.zeros(256, np.float32))
        self.assertEqual(scale, 1)
        self.assertFalse(q.any())
        # Observed DurIAN decoder calls. Odd 10 ms rows carry over, and the
        # two delayed phones join the final input block before quantization.
        np.testing.assert_array_equal(_batches([10, 24, 1, 9]), [22])
        np.testing.assert_array_equal(_batches([10, 10, 18, 1, 11]), [10, 15])
        np.testing.assert_array_equal(_batches([10, 9, 8, 1, 10, 22, 1, 9]), [9, 5, 21])

    def test_reference_wrapper(self):
        # Pin the ARM64 build whose length regulator (0x2276d8), even-row
        # selection (0x228120) and linear interpolator (0x228284) we checked.
        lib = (DEFAULT_ROOT / "搜狗/动态库/arm64-v8a/libsgtts.so").read_bytes()
        self.assertEqual(lib[0x1d8:0x1ec].hex(), "e2917736d401f3b2876f0986b16d501a52692e2e")
        self.assertEqual(struct.unpack_from("<ddf", lib, 0x3f4d70), (1e-6, .01, 40))
        # MelGAN's two MOV immediates construct the coefficient used at 0x27dee8.
        lo, hi = struct.unpack_from("<II", lib, 0x27dc94)
        bits = (lo >> 5 & 0xffff) | (hi >> 5 & 0xffff) << 16
        self.assertEqual(struct.pack("<I", bits), struct.pack("<f", .3))

    def test_mel_interpolation(self):
        mel = np.arange(5, dtype=np.float32)[:, None]
        for speed, expected in ((1, [0, 1, 2, 3, 4]), (2, [0, 2]),
                                (1.5, [0, 1.5, 3]), (.5, np.arange(0, 4, .5))):
            with self.subTest(speed=speed):
                np.testing.assert_array_equal(_resample_mel(mel, speed).ravel(), expected)

    def test_native_cues_follow_mel_positions(self):
        src = Path(__file__).parent
        with TemporaryDirectory() as directory:
            lib = Path(directory) / "timing.so"
            subprocess.run([os.environ.get("CC", "cc"), "-std=c11", "-O3", "-fPIC",
                            "-dynamiclib" if sys.platform == "darwin" else "-shared",
                            "-I", BUILD / "generated", src / "sg_decoder.c", src / "sg_encoder.c",
                            "-lm", "-o", lib], check=True)
            convert = ct.CDLL(str(lib)).sg_mel_counts
            convert.argtypes = [ct.POINTER(ct.c_int), ct.c_int, ct.c_int, ct.c_float]
            convert.restype = None
            # Each input row stores its own index. Interpolating the ramp gives
            # the source position of every emitted row, including fractional ones.
            steps = [1] * 190 + [2]
            ramp = np.arange(sum(steps) // 2, dtype=np.float32)[:, None]
            for speed in (.5, .75, .9, .9999995, 1, 1.25, 1.5, 1.75, 2):
                with self.subTest(speed=speed):
                    positions = _resample_mel(ramp, speed).ravel()
                    expected = np.searchsorted(positions, np.cumsum(steps) / 2)
                    counts = (ct.c_int * len(steps))(*steps)
                    convert(counts, len(steps), len(positions), speed)
                    np.testing.assert_array_equal(np.cumsum(counts), expected)
                    self.assertEqual(sum(counts), len(positions))

    def test_malformed_mel(self):
        for x in (np.zeros((0, 80)), np.zeros((1, 79)), np.full((1, 80), np.nan)):
            with self.assertRaises(ValueError):
                vocode(b"", [], x)
        with self.assertRaises(ValueError):
            list(vocode_chunks(b"", [], np.zeros((1, 80)), chunk_frames=0))

    def test_native_vocoder_against_arm64(self):
        # Graph 5 ends the packed file with contiguous float32 tensors.
        raw = next(MODELS.glob("*/yunlong.backend.bin")).read_bytes()
        body, (_, _, size) = pack(raw)
        count = sum(t["count"] for layer in parse_backend(raw)[4] for t in layer["tensors"])
        weights = np.zeros(size, np.float32)
        weights[-count:] = np.frombuffer(body, "<f4", count, len(body) - 4 * count)
        with TemporaryDirectory() as directory:
            lib = Path(directory) / "vocoder.so"
            subprocess.run([os.environ.get("CC", "cc"), "-std=c11", "-O3", "-fPIC",
                            "-dynamiclib" if sys.platform == "darwin" else "-shared",
                            "-I", BUILD / "generated", Path(__file__).with_name("sg_vocoder.c"),
                            "-lm", "-o", lib], check=True)
            native = ct.CDLL(str(lib))
            full, stream = native.sg_vocode, native.sg_vocode_stream
            array = np.ctypeslib.ndpointer(dtype=np.float32, flags="C_CONTIGUOUS")
            full.argtypes = [array, array, ct.c_int, array]
            stream.argtypes = [array, array, ct.c_int, ct.c_int, array]
            # Hash the raw output of 0x27e374, alternating flushed and
            # ten-frame calls. All cases reset to the same fresh state.
            rng = np.random.default_rng(20261218)
            digest = hashlib.sha256()
            for n in (3, 10, 11, 16, 61, 87, 120):
                mel = rng.uniform(-.02, .73, (n, 80)).astype(np.float32)
                pcm = np.empty(n * 320, np.float32)
                self.assertEqual(full(weights, mel, n, pcm), 0)
                digest.update(pcm)
                pcm = pcm[:-800]
                self.assertEqual(stream(weights, mel, n, 0, pcm), 0)
                digest.update(pcm)
                for start in range(60, n, 50):
                    left = start - 30
                    window = np.empty((n - left) * 320 - 800, np.float32)
                    self.assertEqual(stream(weights, mel[left:], n-left, left, window), 0)
                    np.testing.assert_array_equal(window[30*320-800:], pcm[start*320-800:])
            self.assertEqual(digest.hexdigest(), "57b21ad12d77e2fb395f8f6e585a4fa9ceb944787f397c403d806edc21b0fbc9")

    def test_chunk_boundaries(self):
        data = next(MODELS.glob("*/yunlong.backend.bin")).read_bytes()
        graphs = parse_backend(data)
        mel = np.random.default_rng(1).uniform(0, 0.7, (71, 80)).astype(np.float32)
        blocks = list(vocode_chunks(data, graphs, mel, chunk_frames=17))
        self.assertEqual([len(x) for x in blocks], [17 * 320] * 4 + [3 * 320])
        np.testing.assert_allclose(np.concatenate(blocks), vocode(data, graphs, mel), atol=2e-6)

    def test_local_frequency_response(self):
        models = sorted(MODELS.glob("*/*.backend.bin"))
        self.assertEqual(len(models), 5)
        for path in models:
            data = path.read_bytes()
            graphs = parse_backend(data)
            with self.subTest(model=path.name, input="silence"):
                quiet = vocode(data, graphs, np.zeros((16, 80), np.float32))
                self.assertLess(np.sqrt(np.mean(quiet**2)), 1e-4)
            for band, low, high in ((10, 300, 500), (40, 1400, 2000), (79, 6600, 7900)):
                with self.subTest(model=path.name, band=band):
                    # A narrow Gaussian in mel space should excite a matching PCM band.
                    envelope = 0.7 * np.exp(-0.5 * ((np.arange(80) - band) / 1.3)**2)
                    pcm = vocode(data, graphs, np.tile(envelope, (40, 1)))
                    self.assertEqual(pcm.shape, (40 * 320,))
                    self.assertEqual(pcm.dtype, np.float32)
                    middle = pcm[4 * 320:-2 * 320]
                    energy = abs(np.fft.rfft(middle * np.hanning(len(middle))))
                    peak = np.fft.rfftfreq(len(middle), 1 / 16000)[energy.argmax()]
                    self.assertTrue(low <= peak <= high, f"unexpected peak at {peak:.2f} Hz")


if __name__ == "__main__":
    unittest.main()
