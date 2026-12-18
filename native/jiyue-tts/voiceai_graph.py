"""CPU reference for the VoiceAI mixed VITS graph inputs and custom operators.

tx_encoder and tx_decoder execute the graphs from the local exports. This CLI
only reports config data and graph inputs. No vendor library is loaded.
Code addresses below are for the bundled arm64 libliteavsdk_voiceai.so,
build ID 25be9fd30d93d09badafdf6889aa4aed9d4edbc6.
"""
import argparse
from dataclasses import dataclass
from functools import partial
import json
from pathlib import Path

import numpy as np

from catalog import DEFAULT_ROOT
from tx_f0 import correct_initials
from voiceai_text import tokenize


SPEAKERS = {"shixiong": "师兄_shixiong", "shimei": "师妹_shimei"}
RATES = {"16k": 16000, "22k": 22050}


@dataclass(frozen=True)
class Profile:
    sample_rate: int
    hidden_channels: int
    hop_length: int
    noise_scale: float
    length_scale: float
    noise_w: float
    ids: dict


def load_profile(voice, quality, root=DEFAULT_ROOT):
    rate = RATES[quality]
    folder = root / "腾讯 VoiceAI" / "音色模型" / SPEAKERS[voice]
    config = json.loads((folder / f"config_{quality}.json").read_bytes())
    # 0x64a07c, 0x66d8e0, 0x670110: 22k omits this field, 16k overrides it.
    hidden = config.get("hidden_channels", 192)
    if (config["speaker_id_map"] != {voice: 0} or config["num_speakers"] != 1
            or config["audio"]["sample_rate"] != rate or config["phoneme_type"] != "mixed"
            or hidden != (96 if quality == "16k" else 192) or config["hop_length"] != 256):
        raise ValueError("unexpected VoiceAI voice or graph configuration")
    ids = {}
    for phone, entry in config["phoneme_id_map"].items():
        if len(entry) != 1 or type(entry[0]) is not int:
            raise ValueError("invalid phoneme ID")
        ids[phone] = entry[0]
    if set(ids.values()) != set(range(config["num_symbols"])):
        raise ValueError("incomplete phoneme ID map")
    inference = config["inference"]
    settings = [inference[k] for k in ("noise_scale", "length_scale", "noise_w")]
    if not np.all(np.isfinite(settings)) or min(settings) < 0 or settings[1] == 0:
        raise ValueError("invalid inference scales")
    return Profile(rate, hidden, config["hop_length"], *settings, ids)


def _box_muller(count, *, pairs=False):
    # 0x6721b0 and 0x671228: SplitMix64 starts afresh for each tensor.
    u = np.arange(1, 2 * count + 1, dtype=np.uint64)
    u = u * np.uint64(0x9E3779B97F4A7C15) + np.uint64(1234)
    u = (u ^ (u >> 30)) * np.uint64(0xBF58476D1CE4E5B9)
    u = (u ^ (u >> 27)) * np.uint64(0x94D049BB133111EB)
    u = (u ^ (u >> 31)).astype(np.float32) * np.float32(2.0 ** -64)
    radius = np.sqrt(-2.0 * np.log(np.maximum(1e-7, u[::2])))
    angle = u[1::2] * np.float32(2.0 * np.pi)
    cosine = radius * np.cos(angle)
    if pairs:
        return np.column_stack((cosine, radius * np.sin(angle))).ravel()
    return cosine


def encoder_inputs(profile, tokens):
    """encdp inputs, in graph order (0x670510, 0x6711ec)."""
    if not tokens:
        raise ValueError("empty token sequence")
    try:
        ids = np.array([profile.ids[token] for token in tokens], dtype=np.int32)
    except KeyError as e:
        raise ValueError(f"unknown phoneme: {e.args[0]}") from e
    noise = np.zeros((2, ids.size), np.float32)
    if profile.noise_w:
        noise[:] = _box_muller(ids.size, pairs=True).reshape(noise.shape) * profile.noise_w
    return ids, noise


def path_attention(profile, mean, log_scale, log_duration, speed=1.0, *, max_frames=8192):
    """Map encdp outputs to flowdec input. max_frames bounds a single clause."""
    mean, log_scale, log_duration = [np.asarray(x, np.float32)
                                     for x in (mean, log_scale, log_duration)]
    if (mean.ndim != 2 or mean.shape[0] != profile.hidden_channels or mean.size == 0
            or log_scale.shape != mean.shape or log_duration.shape != (mean.shape[1],)):
        raise ValueError("invalid encdp shapes")
    if not all(np.isfinite(x).all() for x in (mean, log_scale, log_duration)):
        raise ValueError("nonfinite encdp result")
    # 0x67101c..0x671110 and 0x67138c..0x671434. The exponential uses doubles.
    effective_speed = np.float32(speed) * (np.float32(1) / np.float32(profile.length_scale))
    if not np.isfinite(effective_speed) or effective_speed <= 0:
        raise ValueError("invalid speed")
    with np.errstate(over="ignore"):
        scale = 1.0 / float(effective_speed)
        durations = np.maximum(1, np.ceil(np.exp(log_duration.astype(np.float64)) * scale))
    if not 0 < durations.sum() <= min(max_frames, np.iinfo(np.int32).max):
        raise ValueError("predicted clause exceeds frame budget")
    durations = durations.astype(np.int32)
    latent = np.repeat(mean, durations, axis=1)
    if profile.noise_scale:
        # 0x67191c..0x671aac: each frame gets independent samples in channel order.
        sigma = np.exp(np.clip(log_scale, -10, 10))
        normals = _box_muller(latent.size).reshape(latent.shape[::-1]).T
        latent += profile.noise_scale * (normals * np.repeat(sigma, durations, axis=1))
    if not np.isfinite(latent).all():
        raise ValueError("nonfinite latent tensor")
    return latent, durations


def infer(profile, tokens, encdp, flowdec, speed=1.0, *, f0_backend=None):
    """Connect two separately supplied graph callables (0x66ffdc..0x6700fc).

    Supply the analysis and resynthesis routines documented by correct_initials
    to apply the group-level F0 correction. By default return raw graph PCM.
    """
    ids, noise = encoder_inputs(profile, tokens)
    outputs = encdp(ids, noise)
    if len(outputs) < 3:
        raise ValueError("encdp needs at least three outputs")
    # NCNN Mat can contain singleton dimensions. 0x671368 and 0x67185c
    # validate logical element counts and read the first N duration values.
    mean, log_scale, log_duration = [np.asarray(x) for x in outputs[:3]]
    size = profile.hidden_channels * ids.size
    if mean.size != size or log_scale.size != size or log_duration.size < ids.size:
        raise ValueError("encdp token count mismatch")
    shape = (profile.hidden_channels, ids.size)
    latent, durations = path_attention(profile, mean.reshape(shape), log_scale.reshape(shape),
                                       log_duration.ravel()[:ids.size], speed)
    pcm = np.asarray(flowdec(latent), dtype=np.float32).ravel()
    if pcm.size != latent.shape[1] * profile.hop_length or not np.isfinite(pcm).all():
        raise ValueError("invalid flowdec PCM")
    if f0_backend is not None:
        pcm = correct_initials(profile, ids, durations, pcm, f0_backend)
    return pcm, durations


def flip(values, axes):
    """NCNN Flip, signed axes normalized into a set (0x672fb0..0x672fe8)."""
    values = np.asarray(values)
    axes = tuple(axes)
    if not 1 <= values.ndim <= 4 or any(not -values.ndim <= i < values.ndim for i in axes):
        raise ValueError("invalid Flip axes or rank")
    return np.flip(values, tuple({i % values.ndim for i in axes})).copy()


def relative_embeddings(x, *, inverse=False):
    """K (relative to absolute) or V (absolute to relative), 0x673344 and 0x6734e8."""
    x = np.asarray(x)
    if x.ndim < 2 or x.shape[-1] != (x.shape[-2] if inverse else 9):
        raise ValueError("invalid relative embedding shape")
    n = x.shape[-2]
    output = np.zeros((*x.shape[:-1], 9 if inverse else n), x.dtype)
    for offset in range(-4, 5):
        i = np.arange(max(0, -offset), min(n, n - offset))
        if inverse:
            output[..., i, offset + 4] = x[..., i, i + offset]
        else:
            output[..., i, i + offset] = x[..., i, offset + 4]
    return output


def inverse_spline(parameters, values):
    """PiecewiseRationalQuadraticTransform, 10 bins, identity tails (0x67367c)."""
    # Graph tensors are float32. Keep float64 for analytical forward/inverse
    # checks where callers supply explicit double-precision knots.
    dtype = np.result_type(np.asarray(parameters), np.asarray(values), np.float32)
    params, y = np.asarray(parameters, dtype), np.asarray(values, dtype)
    if (y.ndim != 1 or params.shape != (y.size, 29)
            or not np.isfinite(y).all() or not np.isfinite(params).all()):
        raise ValueError("invalid spline tensors")
    inside = (y >= -5) & (y <= 5)
    result = y.copy()
    y, params = y[inside], params[inside]
    if not y.size:
        return result.astype(np.float32)

    def knots(logits):
        # The SDK rounds each scaled logit before finding the maximum. Its
        # two sums are sequential, unlike NumPy's pairwise reduction.
        scaled = logits * dtype.type(1 / np.sqrt(192.0))
        scores = np.exp(scaled - scaled.max(axis=1, keepdims=True), dtype=np.float64).astype(dtype)
        norm = np.cumsum(scores, axis=1)[:, -1:]
        widths = .001 + .99 * (scores / norm)
        cumulative = np.pad(np.cumsum(widths, axis=1), ((0, 0), (1, 0)))
        cumulative[:, -1] = 1
        return 10 * cumulative - 5

    xk, yk = knots(params[:, :10]), knots(params[:, 10:20])
    logits = np.pad(params[:, 20:], ((0, 0), (1, 1)), constant_values=.5397424697875977)
    exps = np.exp(-np.abs(logits), dtype=np.float64).astype(dtype)
    slopes = .001 + (np.maximum(logits, 0) + np.log(1 + exps, dtype=np.float64).astype(dtype))
    row = np.arange(y.size)
    k = (y[:, None] >= yk[:, 1:-1]).sum(axis=1)
    width = xk[row, k + 1] - xk[row, k]
    height = yk[row, k + 1] - yk[row, k]
    delta = height / width
    d0, d1 = slopes[row, k], slopes[row, k + 1]
    dy = y - yk[row, k]
    term = dy * (d0 + d1 - 2 * delta)
    a = height * (delta - d0) + term
    b = height * d0 - term
    c = -delta * dy
    theta = 2 * c / (-b - np.sqrt(np.maximum(0, b * b - 4 * a * c)))
    result[inside] = xk[row, k] + width * theta
    return result.astype(np.float32)


# Names registered at 0x672b0c..0x672c04 include both short and fully qualified forms.
CUSTOM_LAYERS = {
    "Flip": flip,
    "RelativePositionEmbedding": relative_embeddings,
    "relative_embeddings_k_module": relative_embeddings,
    "relative_embeddings_v_module": partial(relative_embeddings, inverse=True),
    "PiecewiseRationalQuadraticTransform": inverse_spline,
    "piecewise_rational_quadratic_transform_module": inverse_spline,
}
for _name in ("relative_embeddings_k_module", "relative_embeddings_v_module"):
    CUSTOM_LAYERS["piper.train.vits.attentions." + _name] = CUSTOM_LAYERS[_name]
CUSTOM_LAYERS["piper.train.vits.modules.piecewise_rational_quadratic_transform_module"] = inverse_spline


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=DEFAULT_ROOT)
    parser.add_argument("--text", default="你好，Hello world。")
    args = parser.parse_args()
    phones = tokenize(args.text)
    results = []
    for speaker in SPEAKERS:
        for quality in RATES:
            profile = load_profile(speaker, quality, args.root)
            ids, noise = encoder_inputs(profile, phones)
            results.append(dict(voice=speaker, sample_rate=profile.sample_rate,
                                channels=profile.hidden_channels, hop_length=profile.hop_length,
                                ids=ids.tolist(), noise_shape=noise.shape))
    print(json.dumps(dict(tokens=phones, encdp_inputs=results, inference_run=False),
                     ensure_ascii=False, indent=2))
