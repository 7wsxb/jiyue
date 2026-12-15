"""Pack verified VoiceAI 16 kHz tensors in the layout used by libjiyue_tts."""
import struct
import zlib

from catalog import BUILD, DEFAULT_ROOT, check_active
from tencent_probe import verify_package
from tx_model import VOICES, load
from voiceai_graph import SPEAKERS, load_profile


def pack(voice):
    profile = load_profile(voice, "16k")
    if (profile.noise_scale, profile.length_scale, profile.noise_w) != (.667, 1., 0.):
        raise ValueError("unknown duration or synthesis configuration")
    spans = []
    payload = bytearray()
    for base, stage in [(0, "encdp"), (407, "flowdec")]:
        for layer in load(voice, "16k", stage):
            if not layer.weights:
                continue
            w, *bias = layer.weights
            half = layer.op in (8, 12, 81, 83)
            if layer.op in (8, 81, 83):
                # Contiguous output channels for both ordinary and transposed convolutions.
                w = w.reshape(layer.params[0], -1, layer.params[1]).transpose(2, 1, 0)
            payload += w.astype("<f2" if half else "<f4", copy=False).tobytes()
            if bias:
                payload += bias[0].astype("<f4", copy=False).tobytes()
            spans.append((base + layer.index, int(half), w.size, bias[0].size if bias else 0))
    crc = zlib.crc32(payload)
    header = struct.pack("<4sIII", b"JYT1", VOICES[voice], len(payload), crc)
    return header + payload, crc, spans


def main():
    check_active(DEFAULT_ROOT)
    (BUILD / "models").mkdir(parents=True, exist_ok=True)
    (BUILD / "generated").mkdir(parents=True, exist_ok=True)
    folder = DEFAULT_ROOT / "腾讯 VoiceAI"
    names = {f"config_{rate}.json" for rate in ("16k", "22k")}
    names.update(f"{stage}_{rate}.ncnn.liteav{kind}" for stage in ("encdp", "flowdec")
                 for rate in ("16k", "22k") for kind in ("params", "bin"))
    layout = None
    valid = []
    for voice, ident in VOICES.items():
        verify_package(folder / "音色模型" / SPEAKERS[voice],
                       folder / "原始压缩包" / f"voice_{voice}_3.0.zip", names)
        model, crc, spans = pack(voice)
        if layout is not None and layout != spans:
            raise ValueError("incompatible speaker tensor layout")
        layout = spans
        valid.append(f"(id == {ident} && crc == 0x{crc:08x}u)")
        (BUILD / "models" / (voice + ".jyt")).write_bytes(model)
        print(f"{voice}.jyt: {len(model):,} bytes")
    count = sum(n + b for _, _, n, b in layout)
    header = [
        "/* Generated from tx_convert.py. Shared tensor layout, per-voice CRCs. */",
        f"#define TX_PACKED_BYTES {len(model)-16}u",
        f"#define TX_WEIGHT_COUNT {count}u",
        "static inline int tx_valid_crc(int id, unsigned crc) {",
        "    return " + " || ".join(valid) + ";", "}",
        "#ifdef TX_LOADER",
        "static const struct { unsigned short index, half; unsigned nw, nb; } tx_spans[] = {",
        *("    {%d, %d, %d, %d}," % entry for entry in layout),
        "};", "#endif", "",
    ]
    (BUILD / "generated/tx_offsets.h").write_text("\n".join(header))


if __name__ == "__main__":
    main()
