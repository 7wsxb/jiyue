"""Run the original X40 DATs end-to-end as an offline Mandarin experiment."""

import argparse
import json
from pathlib import Path
import wave

import numpy as np

from catalog import DEFAULT_ROOT, assets
from x40_features import duration_features, frame_features
from x40_front import phones_for_text
from x40_recurrent import SPEAKERS, X40Model
from x40_vocoder import RATE, denormalize, render


def load_voice(identifier, root=DEFAULT_ROOT / "讯飞 X40"):
    root = Path(root).resolve()
    config = json.loads((root / "iflyx40_ext_config.json").read_text(encoding="utf-8"))
    if identifier not in SPEAKERS:
        raise ValueError("Unknown X40 voice")
    voice, = [v for v in config["speakers"] if not v["online"] and v["identifier"] == identifier]
    folder = root / "音色模型" / (voice["name"] + "_" + identifier)
    dat, = [root / name for name, _ in assets(root, folder, voice) if name.endswith(".dat")]
    return X40Model.from_dat(dat.read_bytes(), SPEAKERS[identifier])


def predict(model, text, speed=1):
    if not .5 <= speed <= 2:
        raise ValueError("expected X40 speed in [0.5, 2]")
    phones, breaks = phones_for_text(text)
    binary = duration_features(phones, breaks)
    # Output 0 is the whole-phone estimate. Components 1..5 are individually
    # rounded and clamped to at least one 5 ms frame, then summed.
    durations = model.duration(binary)
    states = np.maximum(1, np.floor(durations[:, 1:] / np.float32(speed) + .5)).astype(np.int32)
    lengths = states.sum(axis=1)
    auxiliary = np.concatenate([frame_features(row, *model.scales) for row in states])
    normalized = model.acoustic(np.repeat(binary[:, :898], lengths, axis=0),
                                np.minimum(auxiliary, 127 / 64))
    return lengths, denormalize(normalized, model.stats)


def synthesize(model, text, speed=1):
    lengths, frames = predict(model, text, speed)
    signal = render(frames)
    peak = np.max(np.abs(signal))
    if not np.isfinite(peak) or peak <= 0:
        raise ValueError("Invalid X40 waveform")
    pcm = np.clip(signal, -32768, 32767).astype("<i2")
    return pcm, {"speaker_id": model.speaker_id, "phones": len(lengths),
                 "frames": len(frames), "sample_rate": RATE, "samples": len(pcm),
                 "voiced_fraction": round(float(np.mean(frames[:, 44] >= .5)), 3)}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("voice", choices=SPEAKERS)
    parser.add_argument("text", help="short Mandarin test sentence")
    parser.add_argument("wav", type=Path, help="new WAV file")
    args = parser.parse_args()
    pcm, report = synthesize(load_voice(args.voice), args.text)
    args.wav.parent.mkdir(parents=True, exist_ok=True)
    with args.wav.open("xb") as out, wave.open(out, "wb") as stream:
        stream.setparams((1, 2, RATE, 0, "NONE", "not compressed"))
        stream.writeframes(pcm.tobytes())
    print(json.dumps(report))


if __name__ == "__main__":
    main()
