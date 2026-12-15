"""VoiceAI operator and interface tests. No vendor code or voice inference."""
from dataclasses import replace
import unittest

import numpy as np

from catalog import DEFAULT_ROOT
from voiceai_graph import (CUSTOM_LAYERS, SPEAKERS, encoder_inputs, flip, infer,
                           inverse_spline, load_profile, path_attention, tokenize)
from voiceai_text import normalize


class VoiceAiGraphTest(unittest.TestCase):
    def test_static_evidence(self):
        path = DEFAULT_ROOT / "腾讯 VoiceAI/动态库/arm64-v8a/libliteavsdk_voiceai.so"
        data = path.read_bytes()
        self.assertGreater(data.find(bytes.fromhex("25be9fd30d93d09badafdf6889aa4aed9d4edbc6")), 0)
        for name in CUSTOM_LAYERS:
            self.assertGreater(data.find(name.encode() + b"\0"), 0, name)
        for message in (b"encoder duration noise shape must be [2, token_count]",
                        b"unexpected encdp graph interface", b"unexpected flowdec graph interface",
                        b"Chinese initial and final have different tones",
                        b"PathAttention output is not finite"):
            self.assertGreater(data.find(message), 0, message)

    def test_mixed_graph_inputs(self):
        tokens = tokenize("你好，Hello world。")
        for voice in SPEAKERS:
            for quality, channels, rate, hello in (("16k", 96, 16000, [111, 84, 120, 125]),
                                                   ("22k", 192, 22050, [146, 89, 149, 126])):
                profile = load_profile(voice, quality)
                self.assertEqual((profile.hidden_channels, profile.sample_rate), (channels, rate))
                ids, noise = encoder_inputs(profile, tokens)
                self.assertEqual(ids.dtype, np.int32)
                self.assertEqual(ids[:13].tolist(), [1, 72, 0, 10, 39, 65, 0, 14, 32, 66, 0, 72, 0])
                self.assertEqual(ids[13:21:2].tolist(), hello)
                self.assertEqual(ids[-3:].tolist(), [69, 0, 2])
                self.assertEqual(noise.shape, (2, len(tokens)))
                self.assertEqual(noise.dtype, np.float32)
                self.assertFalse(noise.any())

    def test_lexicon_and_unsupported_input(self):
        self.assertEqual(tokenize("重庆银行")[3:-1],
                         "ch ong 2 _ q ing 4 _ y in 2 _ h ang 2 _".split())
        self.assertEqual(tokenize("爱")[3:-1], ["Ø", "ai", "4", "_"])
        for text in ("", "……", "🦁", "字\x00符"):
            with self.assertRaises(ValueError):
                tokenize(text)
        with self.assertRaises(ValueError):
            encoder_inputs(load_profile("shixiong", "16k"), ["EN:AA"])

    def test_numbers_and_calendar(self):
        for source, expected in {
            "第123章，007": "第一百二十三章，零零七",
            "1,000,000和3.14159。": "一百万和三点一四一五九。",
            "13012345566": "一三零一二三四五五六六",
            "2026年01月02日": "二零二六年一月二日",
            "2024-02-29，2026/12/15": "二零二四年二月二十九日，二零二六年十二月十五日",
            "2026.1.7号": "二零二六年一月七号",
            "￥1,234.50、¥123.05、12.00元": "一千二百三十四元五角、一百二十三元零五分、十二元",
            "￥0.05，￥1.5万，99元": "五分，一点五万元，九十九元",
            "-5.1% 和 ８０％": "负百分之五点一 和 百分之八十",
        }.items():
            self.assertEqual(normalize(source), expected)
            self.assertEqual(tokenize(source), tokenize(expected))
        self.assertNotIn("年", normalize("2023-02-29"))

    def test_english_and_language_boundaries(self):
        self.assertEqual(tokenize("zqxqzzzzz"), tokenize("Z Q X Q Z Z Z Z Z"))
        self.assertEqual(tokenize("ＡＩ"), tokenize("A I"))
        self.assertEqual(tokenize("I’m"), tokenize("I'm"))
        self.assertEqual(tokenize("“你好……”"), tokenize("你好..."))
        mixed = tokenize("《你好》 Hello, world!\r\n重庆银行？")
        self.assertEqual(mixed.count("EN: "), 1)
        self.assertEqual(mixed.count(" "), 1)
        self.assertIn("EN:,", mixed)
        self.assertIn("EN:!", mixed)
        self.assertIn("？", mixed)
        self.assertEqual(mixed.count("<br>"), 1)
        for voice in SPEAKERS:
            for quality in ("16k", "22k"):
                ids, _ = encoder_inputs(load_profile(voice, quality), mixed)
                self.assertEqual(len(ids), len(mixed))

    def test_attention_duration_and_noise(self):
        profile = replace(load_profile("shimei", "16k"), noise_scale=0)
        mean = np.tile([1, 2, 3], (96, 1))
        scales = np.zeros_like(mean)
        logw = np.log([.01, 1.5, 3.5])
        latent, d = path_attention(profile, mean, scales, logw)
        np.testing.assert_array_equal(d, [1, 2, 4])
        np.testing.assert_array_equal(latent[0], [1, 2, 2, 3, 3, 3, 3])
        _, d = path_attention(profile, mean, scales, logw, speed=2)
        np.testing.assert_array_equal(d, [1, 1, 2])
        profile = replace(profile, noise_scale=1, noise_w=1)
        _, noise = encoder_inputs(profile, ["^", "n", "$"])
        np.testing.assert_allclose(noise.ravel(), [-.6610673, -.4365619, -.6182605,
                                                   1.6779196, -.2945263, -.7497332], atol=1e-6)
        latent, _ = path_attention(profile, mean, scales, logw)
        np.testing.assert_allclose(latent[:3, 0] - 1, noise.ravel()[::2], atol=1e-6)
        self.assertFalse(np.array_equal(latent[:, 1], latent[:, 2]))
        self.assertEqual(latent.dtype, np.float32)
        clipped, _ = path_attention(profile, mean, scales + 10, logw)
        huge, _ = path_attention(profile, mean, scales + 100, logw)
        np.testing.assert_array_equal(clipped, huge)

    def test_tensor_contract_and_limits(self):
        profile = load_profile("shixiong", "22k")
        mean = np.zeros((192, 2))
        for logw in ([0], [0, np.nan], [0, 1e5], [8.5, 8.5]):
            with self.assertRaises(ValueError):
                path_attention(profile, mean, mean, logw)
        for speed in (0, -1, np.inf):
            with self.assertRaises(ValueError):
                path_attention(profile, mean, mean, [0, 0], speed)
        with self.assertRaises(ValueError):
            path_attention(profile, mean.T, mean.T, [0, 0])

        def encoder(ids, noise):
            return mean, mean, [0, 0]

        with self.assertRaisesRegex(ValueError, "token count"):
            infer(profile, ["^", "n", "$"], encoder, None)
        for invalid_pcm in (np.zeros(511), np.full(512, np.inf)):
            with self.assertRaisesRegex(ValueError, "PCM"):
                infer(profile, ["^", "$"], encoder, lambda latent: invalid_pcm)

        # NCNN singleton axes and extra graph outputs must not affect the bridge.
        def padded_encoder(ids, noise):
            return mean[None, ...], mean[:, None, :], [[0, 0, 6]], None

        def decoder(latent):
            self.assertEqual(latent.shape, (192, 2))
            return np.zeros((1, 512))

        pcm, d = infer(profile, ["^", "$"], padded_encoder, decoder)
        self.assertEqual(pcm.shape, (512,))
        np.testing.assert_array_equal(d, [1, 1])

    def test_flip_axes(self):
        data = np.arange(24).reshape(2, 3, 4)
        np.testing.assert_array_equal(flip(data, [0, -1, 2]), data[::-1, :, ::-1])
        with self.assertRaises(ValueError):
            flip(data, [-4])

    def test_relative_attention(self):
        key = CUSTOM_LAYERS["RelativePositionEmbedding"]
        value = CUSTOM_LAYERS["piper.train.vits.attentions.relative_embeddings_v_module"]
        for n in (1, 3, 8, 19):
            x = np.arange(2 * n * 9).reshape(2, n, 9)
            y = np.arange(2 * n * n).reshape(2, n, n)
            k, v = key(x), value(y)
            self.assertEqual(np.sum(k * y), np.sum(x * v))
            for i in range(n):
                for j in range(n):
                    self.assertEqual(k[1, i, j], x[1, i, 4+j-i] if abs(j-i) <= 4 else 0)
                for r in range(9):
                    j = i + r - 4
                    self.assertEqual(v[1, i, r], y[1, i, j] if 0 <= j < n else 0)

    def test_inverse_spline(self):
        x = np.linspace(-6, 6, 97)
        params = np.zeros((len(x), 29))
        params[:, 20:] = np.log(np.expm1(.999))
        np.testing.assert_allclose(inverse_spline(params, x), x, atol=1e-6)
        # Forward evaluation with unequal widths, heights and derivatives.
        widths = np.arange(1, 11) / 55
        heights = widths[::-1]
        params[:, :10] = np.sqrt(192) * np.log(widths - .001)
        params[:, 10:20] = np.sqrt(192) * np.log(heights - .001)
        slopes = np.r_[1, np.linspace(.2, 2.8, 9), 1]
        params[:, 20:] = np.log(np.expm1(slopes[1:-1] - .001))
        xk, yk = (np.r_[-5, 10 * np.cumsum(p) - 5] for p in (widths, heights))
        y = x.copy()
        for i, value in enumerate(x):
            if -5 < value < 5:
                k = np.searchsorted(xk, value) - 1
                t = (value - xk[k]) / (10 * widths[k])
                delta = heights[k] / widths[k]
                f = t * (1 - t)
                y[i] = yk[k] + (10 * heights[k] * (delta * t * t + slopes[k] * f)
                                / (delta + (slopes[k] + slopes[k+1] - 2 * delta) * f))
        np.testing.assert_allclose(inverse_spline(params, y), x, atol=1e-6)
        with self.assertRaises(ValueError):
            inverse_spline(params[:, :28], y)


if __name__ == "__main__":
    unittest.main()
