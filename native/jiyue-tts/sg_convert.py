"""Pack five verified Sogou backends into aligned, CPU-ready Jiyue weights."""

import argparse
import hashlib
import json
from pathlib import Path
import struct
import zlib

import numpy as np

from catalog import BUILD, DEFAULT_ROOT, assets, check_active
from sogou_backend import parse_backend


def pack(data):
    body = bytearray()
    offsets, spans, position = [], [], 0
    for g, network in enumerate(parse_backend(data)):
        for l, layer in enumerate(network):
            for j, t in enumerate(layer["tensors"]):
                a = np.frombuffer(data, t["dtype"], t["count"], t["offset"])
                if not np.isfinite(a).all():
                    raise ValueError("nonfinite weights")
                if g == 4 and j == 0:
                    k = layer["params"][0]
                    i, o = layer["input"], layer["output"]
                    if layer["op"] == 0x1000:
                        groups = layer["params"][-2]
                        a = a.reshape(groups, o//groups, i//groups, k).transpose(0, 3, 2, 1)
                    elif layer["op"] == 0x1001:
                        a = a.reshape(i, o, k).transpose(0, 2, 1)
                # Keep int8 tensors compact on disk. The active voice alone
                # expands to aligned floats on load. Never quantize a float tensor.
                position += -position % 4
                offsets.append(f"#define SG_OFFSET_{g}_{l}_{j} {position}")
                offset = len(body)
                fixed = int("scale" in t)
                if fixed:
                    body.extend(struct.pack("<f", t["scale"]))
                spans.append(f"    {{{offset}, {position}, {a.size}, {fixed}}},")
                body.extend(a.tobytes())
                position += a.size
    return body, (offsets, spans, position)


def convert(root, dest):
    check_active(root)
    folder = root / "搜狗"
    config = json.loads((folder / "sg_ext_config.json").read_bytes())
    models = dest / "models"
    models.mkdir(parents=True, exist_ok=True)
    layout = None
    checks = []
    for v in config["speakers"]:
        if v["online"]:
            continue
        ident, name, number = v["identifier"], v["name"], v["type"]
        directory = folder / "音色模型" / f"{name}_{ident}"
        [(path, digest)] = assets(root, directory, v)
        data = (root / path).read_bytes()
        if hashlib.sha256(data).hexdigest() != digest:
            raise ValueError(f"input changed during conversion: {path}")
        body, offsets = pack(data)
        if layout is None:
            layout = offsets, len(body)
        elif layout != (offsets, len(body)):
            raise ValueError(f"unexpected graph layout: {ident}")
        crc = zlib.crc32(body)
        checks.append(f"    case {number}: return crc == 0x{crc:08x}u;")
        header = struct.pack("<4sIII", b"JYS1", number, len(body), crc)
        (models / f"{ident}.jys").write_bytes(header + body)
        print(number, name, ident, len(body) + len(header), "bytes")
    generated = dest / "generated"
    generated.mkdir(parents=True, exist_ok=True)
    (generated / "sg_offsets.h").write_text("\n".join([
        "/* Generated from the verified Sogou graphs. */", *layout[0][0],
        f"#define SG_WEIGHT_BYTES {layout[0][2] * 4}",
        f"#define SG_PACKED_BYTES {layout[1]}",
        "#ifdef SG_LOADER",
        "static const struct { unsigned offset, dest, count, fixed; } sg_spans[] = {",
        *layout[0][1], "};", "#endif",
        "static inline int sg_valid_crc(int voice, unsigned crc) {",
        "    switch (voice) {", *checks, "    default: return 0;", "    }", "}", ""
    ]), encoding="ascii")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=DEFAULT_ROOT)
    parser.add_argument("--dest", type=Path, default=BUILD)
    args = parser.parse_args()
    convert(args.root.resolve(), args.dest)
