"""Build compact, directly mapped JYX1 weights from verified X40 v2.3 resources."""

import argparse
import hashlib
import json
from pathlib import Path
import struct
import zlib

import numpy as np

from catalog import BUILD, DEFAULT_ROOT, assets, check_active
from x40_recurrent import SPEAKERS, X40Model, _ELU, _SIGMOID, _TANH


def _tensors(model):
    # Remove only verified zero padding. Preserve the source integer precision,
    # orientation and row order, including the autoregressive feedback matrix.
    d, a = model._duration.tensors, model._acoustic.tensors
    cropped = {"D0": d[0][:1009], "D2": d[2][:6], "D3": d[3][:6],
               "A0": a[0][:3592], "A1": a[1][:, :44], "A3": a[3][:200],
               "A4": a[4][:200], "A5": a[5][:200, :200]}
    for prefix, group in (("D", d), ("A", a[:-1])):
        for i, tensor in enumerate(group):
            name = prefix + str(i)
            compact = cropped.get(name, tensor)
            if compact is not tensor and np.count_nonzero(compact) != np.count_nonzero(tensor):
                raise ValueError(f"Nonzero X40 padding in {name}")
            yield name, compact


def pack(model):
    body = bytearray(struct.pack("<IIff", model.speaker_id, model._acoustic.cells[0],
                                 *model.scales))
    body.extend(model.stats.astype("<f4", copy=False).tobytes())
    offsets = []
    for name, values in _tensors(model):
        body.extend(bytes(-len(body) % 16))
        offsets.append(f"#define XF_{name} {len(body)}")
        body.extend(values.tobytes())
    return body, offsets


def _activation_tables():
    # One shared copy in the native library for all speakers.
    lines = ["/* Generated fixed-point activation grids from x40_recurrent.py. */"]
    for name, values in (("sigmoid", _SIGMOID >> 16), ("tanh", _TANH >> 16),
                         ("elu", _ELU >> 5)):
        lines.append(f"static const int16_t xf_{name}[] = {{")
        for i in range(0, len(values), 16):
            lines.append("    " + ", ".join(str(int(x)) for x in values[i:i+16]) + ",")
        lines.append("};")
    return "\n".join(lines) + "\n"


def convert(root, dest):
    check_active(root)
    folder = root / "讯飞 X40"
    config = json.loads((folder / "iflyx40_ext_config.json").read_bytes())
    models, generated = dest / "models", dest / "generated"
    models.mkdir(parents=True, exist_ok=True)
    generated.mkdir(parents=True, exist_ok=True)
    layout = None
    checks = []
    for voice in config["speakers"]:
        if voice["online"]:
            continue
        ident, name, number = voice["identifier"], voice["name"], voice["type"]
        directory = folder / "音色模型" / f"{name}_{ident}"
        paths = assets(root, directory, voice)
        [(path, digest)] = [item for item in paths if item[0].endswith(".dat")]
        data = (root / path).read_bytes()
        if hashlib.sha256(data).hexdigest() != digest:
            raise ValueError(f"Input changed during conversion: {path}")
        model = X40Model.from_dat(data, SPEAKERS[ident])
        body, offsets = pack(model)
        if layout is None:
            layout = offsets, len(body)
        if layout != (offsets, len(body)):
            raise ValueError(f"Unexpected X40 graph layout: {ident}")
        crc = zlib.crc32(body)
        checks.append(f"    case {number}: return crc == 0x{crc:08x}u;")
        header = struct.pack("<4sIII", b"JYX1", number, len(body), crc)
        (models / f"{ident}.jyx").write_bytes(header + body)
        print(number, name, ident, len(body) + len(header), "bytes")
    (generated / "x40_offsets.h").write_text("\n".join([
        "/* Generated from the verified X40 graphs. */", *layout[0],
        f"#define XF_PACKED_BYTES {layout[1]}",
        "static inline int xf_valid_crc(int voice, unsigned crc) {",
        "    switch (voice) {", *checks, "    default: return 0;", "    }", "}", ""
    ]), encoding="ascii")
    (generated / "x40_tables.h").write_text(_activation_tables(), encoding="ascii")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=DEFAULT_ROOT)
    parser.add_argument("--dest", type=Path, default=BUILD)
    args = parser.parse_args()
    convert(args.root.resolve(), args.dest)
