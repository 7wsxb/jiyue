import unittest

import numpy as np

from x40_front import phones_for_text, syllable_ids
from x40_vocoder import _filters, denormalize, render, HOP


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

    def test_band_power_and_pitch(self):
        frames = np.zeros((200, 50))
        frames[:, 0] = 4
        frames[:, 41] = np.log(200)
        frames[:, 44] = 1
        frames[:, 45:] = -100
        y = render(frames)
        self.assertEqual(len(y), len(frames) * HOP)
        self.assertGreater(np.corrcoef(y[80:], y[:-80])[0, 1], .99)
        frames[0, 44] = 0
        frames[1, 1:4] = [.8, -.2, .1]
        frames[1, 45:] = [-35, -25, -15, -10, -5]
        harmonic, noise = _filters(frames[:2])
        self.assertFalse(harmonic[0].any())
        self.assertTrue(np.all(np.diff(abs(noise[1] / harmonic[1]))[[31, 63, 127, 191]] > 0))
        power = (np.fft.irfft(harmonic)**2 + np.fft.irfft(noise)**2).sum(axis=1)
        np.testing.assert_allclose(power, 1e4)
        frames[:, 44] = 0
        self.assertLess(abs(np.corrcoef(render(frames)[80:], render(frames)[:-80])[0, 1]), .05)
