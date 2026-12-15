"""Inspect the five graphs stored in a Sogou *.backend.bin without an SDK.

The reader targets the supplied 7.9.486 layouts. Layer opcodes and tensor ranges
come from the file. Component names, axis order and scale interpretation are
hypotheses for independent inference tests, not a vendor specification.
"""
import argparse
import hashlib
import json
import math
import struct
from pathlib import Path

GRAPHS = ("encoder", "length_regulator", "vae", "decoder", "melgan")
LAYERS = (15, 9, 45, 6, 133)


class _Reader:
    def __init__(self, data):
        self.data = data
        self.pos = 0

    def take(self, length):
        start = self.pos
        if length < 0 or start + length > len(self.data):
            raise ValueError(f"invalid {length}-byte span at {start}")
        self.pos += length
        return start

    def integer(self, low=0, high=8192):
        start = self.take(4)
        value = struct.unpack_from("<i", self.data, start)[0]
        if not low <= value <= high:
            raise ValueError(f"unexpected integer {value} at {start}")
        return value

    def real(self):
        start = self.take(4)
        value = struct.unpack_from("<f", self.data, start)[0]
        if not math.isfinite(value):
            raise ValueError(f"nonfinite scalar at {start}")
        return value

    def string(self):
        length = self.integer(1, 128)
        start = self.take(length)
        return self.data[start:self.pos].decode("ascii")

    def layer(self):
        start = self.pos
        i = self.integer(1)
        o = self.integer(1)
        op = self.integer()
        params = []
        tensors = []

        def tensor(name, count, fixed=False):
            t = dict(name=name, count=count, dtype="i1" if fixed else "<f4")
            if fixed:
                t["scale"] = self.real()
                if t["scale"] <= 0:
                    raise ValueError(f"invalid quantization scale at {self.pos - 4}")
            t["offset"] = self.take(count if fixed else count * 4)
            tensors.append(t)

        if op in (0x1000, 0x1001, 0x1800):
            params = [self.integer() for _ in range(8 if op == 0x1001 else 7)]
            kernel, stride, *_, dilation, groups, bias = params
            if not kernel or not stride or not dilation or not groups or i % groups or o % groups or bias > 1:
                raise ValueError(f"invalid convolution at {start}")
            tensor("weight", kernel * i * o // groups, op == 0x1800)
            if bias:
                tensor("bias", o, op == 0x1800)
        elif op in (0x100, 0x101):
            if op == 0x100:
                tensor("bias", o)
            tensor("weight", i * o)
        elif op in (0x110, 0x80D):
            hidden = self.integer(1)
            params = [hidden]
            directions = ("forward", "reverse") if op == 0x110 else ("forward",)
            if o != hidden * len(directions):
                raise ValueError(f"incompatible recurrent width at {start}")
            for direction in directions:
                for name, size in (("weight_ih", i), ("weight_hh", hidden),
                                   ("bias_ih", 1), ("bias_hh", 1)):
                    tensor(f"{direction}.{name}", 3 * hidden * size, op == 0x80D)
        elif op == 0x111:
            params = [self.integer(1)]
            tensor("embedding", params[0] * o)
        elif op in (0x203, 0x209, 0x1200):
            pass
        elif op == 0x205:
            params = [self.real()]
        elif op == 0x402:
            tensor("shift", o)
        elif op == 0x406:
            params = [self.integer(1), self.real()]
            tensor("weight", o)
            tensor("bias", o)
        elif op == 0x408:
            params = [self.real() for _ in range(self.integer(1, 32))]
        elif op == 0x409:
            params = [self.real()]
            for name in ("mean", "variance", "weight", "bias"):
                tensor(name, o)
        elif op == 0x1100:
            params = [self.string()]
        elif op == 0x1101:
            params = [self.string() for _ in range(self.integer(0, 32))]
            params += [self.integer(-8192) for _ in range(self.integer(0, 32))]
        elif op == 0x1103:
            params = [self.integer() for _ in range(4)]
        elif op == 0x1104:
            params = [self.string(), self.integer()]
        else:
            raise ValueError(f"unknown opcode {op:#x} at {start}")
        return dict(offset=start, end=self.pos, input=i, output=o, op=op,
                    params=params, tensors=tensors)


def parse_backend(data: bytes):
    """Return [graph][layer] records with tensor offsets into the original data."""
    reader = _Reader(data)
    graphs = []
    for name, expected in zip(GRAPHS, LAYERS):
        count = reader.integer(1, 1024)
        if count != expected:
            raise ValueError(f"{name} contains {count} layers, expected {expected}")
        layers = []
        for _ in range(count):
            layer = reader.layer()
            if layers and layers[-1]["output"] != layer["input"]:
                raise ValueError(f"dimension mismatch at {layer['offset']}")
            layers.append(layer)
        graphs.append(layers)
    if reader.pos != len(data):
        raise ValueError(f"trailing bytes after {reader.pos}")
    return graphs


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("path", type=Path, help="backend file or directory of voices")
    parser.add_argument("--output", type=Path, help="write a JSON index per voice here")
    args = parser.parse_args()
    paths = sorted(args.path.rglob("*.backend.bin")) if args.path.is_dir() else [args.path]
    if not paths:
        parser.error("no *.backend.bin files found")
    for path in paths:
        data = path.read_bytes()
        graphs = parse_backend(data)
        print(path.name, len(data), "bytes", sum(map(len, graphs)), "layers")
        for name, graph in zip(GRAPHS, graphs):
            print(f"  {name:18} [{graph[0]['offset']-4:7}, {graph[-1]['end']:7}) "
                  f"{len(graph):3} layers   {graph[0]['input']} -> {graph[-1]['output']}")
        if args.output:
            args.output.mkdir(parents=True, exist_ok=True)
            index = dict(file=path.name, sha256=hashlib.sha256(data).hexdigest(),
                         graphs=dict(zip(GRAPHS, graphs)))
            (args.output / (path.name + ".json")).write_text(
                json.dumps(index, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
