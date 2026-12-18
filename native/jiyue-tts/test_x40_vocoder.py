import ctypes as ct
import os
from pathlib import Path
import struct
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest

import numpy as np

from catalog import DEFAULT_ROOT
from ifly_x40 import _irf
from x40_front import phones_for_text, syllable_ids
from x40_vocoder import (_excitation_tables, _filters, _noise_bank, _periods, _pitch,
                         denormalize, excitation_header, render, FFT, HOP, RATE)


class FrontTest(unittest.TestCase):
    def test_contracted_and_apical_finals(self):
        for syl, ids in (("shi", [62, 108]), ("zi", [54, 107]), ("liu", [74, 87]),
                         ("hui", [71, 84]), ("yuan", [94]), ("qu", [58, 81]),
                         ("weng", [106]), ("yun", [98])):
            self.assertEqual(syllable_ids(syl), ids)

    def test_text_and_boundaries(self):
        phones, breaks = phones_for_text("风，雨。")
        self.assertEqual(phones, [(50, 0), (66, 1), (102, 1), (49, 0), (81, 3), (50, 0)])
        self.assertEqual(breaks, [0, 0, 8, 0, 10, 0])
        for bad in ("…", "文字🐱", "三3"):
            with self.assertRaises(ValueError):
                phones_for_text(bad)


class VocoderTest(unittest.TestCase):
    def test_speaker_vocoder_settings(self):
        # 0x11eb90 dispatches metadata tags 2, 3 and 5 to gain, sample
        # mode and flags. 17000 selects the 40-coefficient 16 kHz mode.
        files = list((DEFAULT_ROOT / "讯飞 X40/音色模型").glob("*/*.irf"))
        self.assertEqual(len(files), 3)
        for path in files:
            metadata = _irf(path.read_bytes())[1][0][0]
            self.assertEqual(struct.unpack_from("<I", metadata, 188)[0], 3)
            fields = {}
            for tag, offset, size in struct.iter_unpack("<III", metadata[1024:1060]):
                fields[tag] = bytes(metadata[offset:offset+size])
            self.assertEqual(fields, {2: struct.pack("<f", 3.4), 3: struct.pack("<f", 17000),
                                      5: struct.pack("<I", 6)})

    def test_denormalize_and_guard(self):
        s = np.stack([np.zeros(50), np.full(50, 2)])
        z = np.zeros((1, 50))
        z[0, :2] = [2.0, -2.0]
        np.testing.assert_array_equal(denormalize(z, s)[0, :2], [1, -127 / 128])
        s[1, 4] = 0
        with self.assertRaises(ValueError):
            denormalize(z, s)
        for bad in (np.empty((0, 50)), np.zeros((1, 49)), np.full((2, 50), np.nan)):
            with self.assertRaises(ValueError):
                render(bad)

    def test_q7_pitch_smoothing_within_voiced_runs(self):
        # Successive averages consume the previously truncated center.
        # Include complete five-point windows and incomplete short runs.
        q = np.array([600, 680, 620, 725, 571, 704, 653, 0, 680, 620, 725, 571,
                      0, 725, 600, 700, 0, 600, 700])
        f = np.zeros((len(q), 50))
        f[:, 41] = q / 128
        f[:, 44] = q > 0
        np.testing.assert_array_equal(_pitch(f), [
            108, 140, 136, 162, 149, 181, 164, 100, 202, 195, 288, 86,
            100, 288, 195, 237, 100, 108, 237])
        f[:, 41] = -2
        f[-1, 41] = 12
        np.testing.assert_array_equal(_pitch(f)[-3:], [100, 16, RATE])

    def test_period_rounding_and_noise_blocks(self):
        events = list(_periods(np.full(9, 239)))
        at, frame, residual, period, lengths = map(np.asarray, zip(*events))
        np.testing.assert_array_equal(frame, [0, 1, 2, 3, 3, 4, 5, 6, 7, 8, 8])
        np.testing.assert_array_equal(lengths, [67] * 9 + [66, 67])
        np.testing.assert_array_equal(at + residual, np.cumsum(np.r_[np.float32(0), period[:-1]]))
        np.testing.assert_allclose(period, RATE / 239)
        # At sample 603 the nearest frame is 8. A run of 8 frames has
        # ended, so its final frame must not be repeated.
        self.assertEqual(len(list(_periods(np.full(8, 239)))), 9)
        events = list(_periods(np.array([239]*2 + [100]*3 + [109]*3),
                               np.array([True]*2 + [False]*3 + [True]*3)))
        self.assertEqual([(t, k) for t, k, *_ in events],
                         [(0, 0), (67, 1), (134, 2), (294, 4), (454, 6)])
        self.assertEqual(events[-1][2], -.1087646484375)

    def test_original_spectra_and_phase_grid(self):
        header = Path(__file__).with_name("x40_excitation.h").read_text(encoding="ascii")
        self.assertEqual(header, excitation_header())
        bank = _noise_bank(0)
        self.assertEqual(bank.shape, (40, FFT // 2 + 1))
        np.testing.assert_array_equal(bank[1], _noise_bank(1)[0])
        np.testing.assert_array_equal(bank, _noise_bank(40))
        blocks = np.fft.irfft(bank)
        # Spectra in the shipped bank have six decimal places.
        np.testing.assert_allclose(blocks[:, 2*HOP:], 0, atol=5e-7)
        np.testing.assert_allclose(blocks.mean(axis=1), 0, atol=5e-8)
        self.assertAlmostEqual(np.std(blocks[:, :2*HOP]), 1, delta=.04)

    def test_band_gain_and_pitch(self):
        frames = np.zeros((200, 50))
        frames[:, 0] = 4
        # Q7 log(160) truncates to 160 Hz, hence one pulse per 100 samples.
        frames[:, 41] = 650 / 128
        frames[:, 44] = 1
        frames[:, 45:] = -100
        y = render(frames)
        self.assertEqual(len(y), len(frames) * HOP)
        self.assertGreater(np.corrcoef(y[100:], y[:-100])[0, 1], .99)
        frames[0, 44] = 0
        frames[1, 1:4] = [.8, -.2, .1]
        frames[1, 45:] = [-35, -25, -15, -10, -5]
        harmonic, noise = _filters(frames[:2])
        self.assertFalse(harmonic[0].any())
        self.assertTrue(np.all(np.diff(abs(noise[1] / harmonic[1]))[[31, 63, 127, 191]] > 0))
        # Normalization uses one copy of the real projection at every bin.
        power = (harmonic.real**2 + noise.real**2).sum(axis=1)
        np.testing.assert_allclose(power, 1e4 * 128, rtol=2e-5)
        frames[:, 44] = 0
        self.assertLess(abs(np.corrcoef(render(frames)[80:], render(frames)[:-80])[0, 1]), .05)

    def test_flat_periodic_excitation(self):
        frames = np.zeros((400, 50))
        frames[:, 0] = 4
        frames[:, 41] = np.log(239)
        frames[:, 44] = 1
        frames[:, 45:] = -200
        y = render(frames)
        self.assertEqual(len(y), 400 * HOP)
        middle = y[8000:24000].astype(np.float64)
        spec = abs(np.fft.rfft(middle))
        fundamental = 239
        peak = spec[fundamental]
        self.assertGreater(peak, 0)
        # 0x35e65c adds the pulse directly to each of the 256 bins.
        # Integer epoch gains and the float clock introduce sidebands.
        self.assertLess(spec[np.arange(len(spec)) % fundamental != 0].max(), peak * .04)
        np.testing.assert_allclose(spec[fundamental:32*fundamental:fundamental] / peak,
                                   1, atol=.01)
        short = render(frames[:1])
        self.assertEqual(len(short), HOP)
        self.assertTrue(np.isfinite(short).all())
        clear_a = frames.copy()
        clear_b = frames.copy()
        clear_a[:, 44] = clear_b[:, 44] = 0
        clear_a[:, 41] = np.log(120)
        clear_b[:, 41] = np.log(300)
        np.testing.assert_array_equal(render(clear_a), render(clear_b))


class NativeVocoderTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        temp = TemporaryDirectory()
        cls.addClassCleanup(temp.cleanup)
        dst = Path(temp.name)
        (dst / "sg_offsets.h").touch()
        library = dst / "vocoder.so"
        driver = dst / "driver.c"
        driver.write_text('#include "x40_vocoder.c"\n'
                          'const float *table(int i) {return i ? xf_angle : xf_noise;}\n' + ''.join(
            f'unsigned bits_{name}(float x) {{return as_bits(xf_{name}(x));}}\n'
            for name in ("exp", "sqrt", "sin", "cos")), encoding="ascii")
        subprocess.run([os.environ.get("CC", "cc"), "-std=c11", "-O3", "-fPIC",
                        "-Wall", "-Wextra", "-Werror", f"-I{dst}",
                        "-dynamiclib" if sys.platform == "darwin" else "-shared",
                        f"-I{Path(__file__).parent}", str(driver), "-lm", "-o", str(library)],
                       check=True)
        cls.pcm = ct.CFUNCTYPE(ct.c_int, ct.c_void_p, ct.c_void_p, ct.c_int,
                               ct.c_int, ct.c_int, ct.c_int)
        cls.lib = ct.CDLL(str(library))
        cls.stream = cls.lib.xf_stream
        cls.stream.argtypes = [ct.c_void_p, ct.c_void_p, ct.c_int, ct.c_float, cls.pcm,
                               ct.c_void_p, ct.c_int, ct.c_int]
        cls.stats = np.array([[0] * 50, [1] * 50], dtype=np.float32)

    def test_original_binary32_vectors(self):
        # Reference bits obtained by interpreting the ARM64 v1062 math
        # instructions at 0x13c4e4, 0x13c458, 0x13c68c and 0x13c728.
        angles = [0, 1, -1, 1.5, -3.125, 2.5, 4.25]
        for name, values, expected in (
                ("exp", [0, -.5, 649/128, -2, 4, 5.5, 12], [
                    0x3f800000, 0x3f1b4597, 0x431f395d, 0x3e0a9554, 0x425a6482, 0x4374b123, 0x481ef0b2]),
                ("sqrt", [0, 1, .5, .8, 66, 67, 160], [
                    0x1f1edbca, 0x3f7fff80, 0x3f350487, 0x3f64f930, 0x4101fbfc, 0x4102f72b, 0x414a62ed]),
                ("sin", angles, [
                    0, 0x3f576aa4, 0xbf576aa4, 0x3f7f5bdd, 0xbc87ebc9, 0x3f19357f, 0xbf651dfd]),
                ("cos", angles, [
                    0x3f7ffff3, 0x3f0a5144, 0x3f0a5142, 0x3d90dea1, 0xbf7ff6f5, 0xbf4d17c5, 0xbee4658b])):
            kernel = getattr(self.lib, "bits_" + name)
            kernel.argtypes, kernel.restype = [ct.c_float], ct.c_uint32
            self.assertEqual([kernel(x) for x in values], expected, name)

    def test_compiled_tables_are_exact(self):
        self.lib.table.argtypes = [ct.c_int]
        self.lib.table.restype = ct.POINTER(ct.c_float)
        for i, source in enumerate(_excitation_tables()):
            values = np.ctypeslib.as_array(self.lib.table(i), (source.size,))
            self.assertEqual(values.tobytes(), source.tobytes())

    def native(self, network, volume=1, cancel=False, status=0):
        chunks, labels = [], []

        @self.pcm
        def receive(_, data, count, rate, begin, end):
            chunks.append(ct.string_at(data, 2 * count))
            labels.append((rate, begin, end))
            return int(cancel)

        result = self.stream(network.ctypes.data, self.stats.ctypes.data, len(network),
                             volume, receive, None, 3, 37)
        self.assertEqual(result, status)
        self.assertEqual(labels, [(RATE, 3, 37)] * len(chunks))
        return np.frombuffer(b"".join(chunks), dtype=np.int16), [len(c)//2 for c in chunks]

    def test_mixed_periods_and_clipped_tail(self):
        network = np.zeros((199, 50), np.int16)
        network[:, 0] = 5 * 128
        network[:, 1:4] = [80, -23, 36]
        network[:, 41] = np.arange(len(network)) % 115 + 590
        network[:, 44] = (np.arange(len(network)) % 19 < 13) * 128
        network[:, 45:] = np.array([-35, -25, -15, -10, -5]) * 128
        network[0, 41] = 0  # 16 Hz, a period longer than the FFT.
        for n in (1, 2, 7, 24, 25, 88, 199):
            with self.subTest(length=n):
                target = denormalize(network[:n] / 128, self.stats)
                expected = render(target)
                actual, _ = self.native(network[:n])
                self.assertEqual(len(actual), n * HOP)
                self.assertGreater(np.std(actual), 100)
                self.assertLess(np.max(abs(expected)), 32767)
                np.testing.assert_allclose(actual, expected.astype(np.int16), atol=1, rtol=0)

    def test_long_stream_cancellation_and_length(self):
        network = np.zeros((16000, 50), np.int16)
        network[:, 0] = 4 * 128
        data, chunks = self.native(network)
        self.assertEqual(len(data), 16000 * HOP)
        self.assertEqual(chunks[:3], [24*HOP, 64*HOP, 64*HOP])
        self.assertGreater(np.std(data), 100)
        stopped, sizes = self.native(network, cancel=True, status=1)
        self.assertEqual(sizes, [24*HOP])
        np.testing.assert_array_equal(stopped, data[:24*HOP])
        self.assertFalse(self.native(network[:15], volume=0)[0].any())
        self.assertFalse(self.native(network[:0], status=-1)[1])
        network[-1, 0] = 32767
        self.assertFalse(self.native(network, status=-1)[1])
