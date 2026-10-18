#!/usr/bin/env python3
"""Minimal standalone GGUF metadata reader.

Prints the key/value header of a .gguf file so you can see which chat template,
architecture and context length a model ships with -- without installing
llama.cpp or gguf-py.

Usage:
    python3 scripts/gguf_info.py path/to/model.gguf [--template]
"""
from __future__ import annotations

import argparse
import struct
import sys
from typing import Any

GGUF_MAGIC = 0x46554747  # "GGUF" little endian

# GGUF metadata value types
(UINT8, INT8, UINT16, INT16, UINT32, INT32, FLOAT32, BOOL, STRING, ARRAY, UINT64, INT64, FLOAT64) = range(13)

SCALAR_FMT = {
    UINT8: "<B", INT8: "<b", UINT16: "<H", INT16: "<h", UINT32: "<I", INT32: "<i",
    FLOAT32: "<f", BOOL: "<?", UINT64: "<Q", INT64: "<q", FLOAT64: "<d",
}
TYPE_NAME = {
    UINT8: "uint8", INT8: "int8", UINT16: "uint16", INT16: "int16", UINT32: "uint32",
    INT32: "int32", FLOAT32: "float32", BOOL: "bool", STRING: "string", ARRAY: "array",
    UINT64: "uint64", INT64: "int64", FLOAT64: "float64",
}


class Reader:
    def __init__(self, fh) -> None:
        self.fh = fh

    def raw(self, n: int) -> bytes:
        data = self.fh.read(n)
        if len(data) != n:
            raise EOFError("unexpected end of file")
        return data

    def scalar(self, fmt: str) -> Any:
        return struct.unpack(fmt, self.raw(struct.calcsize(fmt)))[0]

    def string(self) -> str:
        (n,) = struct.unpack("<Q", self.raw(8))
        return self.raw(n).decode("utf-8", "replace")

    def value(self, vtype: int) -> Any:
        if vtype == STRING:
            return self.string()
        if vtype == ARRAY:
            (etype,) = struct.unpack("<I", self.raw(4))
            (count,) = struct.unpack("<Q", self.raw(8))
            if count > 1_000_000:
                # token lists can be huge; skip their payload but report the size
                return f"<{TYPE_NAME.get(etype, etype)}[{count}]>"
            return [self.value(etype) for _ in range(count)]
        fmt = SCALAR_FMT.get(vtype)
        if fmt is None:
            raise ValueError(f"unknown gguf value type {vtype}")
        return self.scalar(fmt)


def read_metadata(path: str):
    with open(path, "rb") as fh:
        r = Reader(fh)
        magic = r.scalar("<I")
        if magic != GGUF_MAGIC:
            raise SystemExit(f"{path}: not a GGUF file (magic={magic:#x})")
        version = r.scalar("<I")
        (n_tensors,) = struct.unpack("<Q", r.raw(8))
        (n_kv,) = struct.unpack("<Q", r.raw(8))
        kv: dict[str, Any] = {}
        for _ in range(n_kv):
            key = r.string()
            (vtype,) = struct.unpack("<I", r.raw(4))
            kv[key] = r.value(vtype)
        return {"version": version, "n_tensors": n_tensors, "n_kv": n_kv, "kv": kv}


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("path")
    ap.add_argument("--template", action="store_true", help="print the full chat template and exit")
    ap.add_argument("--trace", action="store_true", help="print training/tokeniser trace headings")
    args = ap.parse_args()

    info = read_metadata(args.path)
    kv = info["kv"]

    if args.template:
        print(kv.get("tokenizer.chat_template", "<no chat template in this GGUF>"))
        return 0

    print(f"file            : {args.path}")
    print(f"gguf version    : {info['version']}")
    print(f"tensors         : {info['n_tensors']}")
    print(f"metadata keys   : {info['n_kv']}")
    for key in ("general.architecture", "general.name", "general.basename",
                "general.size_label", "general.file_type", "context_length",
                "tokenizer.ggml.model", "tokenizer.ggml.bos_token_id",
                "tokenizer.ggml.eos_token_id", "tokenizer.ggml.add_bos_token",
                "tokenizer.ggml.add_eos_token", "tokenizer.chat_template"):
        for k in (key, f"{kv.get('general.architecture', '')}.{key}"):
            if k in kv:
                val = kv[k]
                if isinstance(val, str) and len(val) > 400:
                    val = val[:400] + f"... [{len(val)} chars total, use --template]"
                print(f"{k:<32}: {val}")
                break

    arch = kv.get("general.architecture", "")
    n_ctx_train = kv.get(f"{arch}.context_length")
    if n_ctx_train:
        print(f"{'train context':<32}: {n_ctx_train}")

    # rough parameter count from tensor shapes if present
    if args.trace:
        for k, v in sorted(kv.items()):
            if "rope" in k or "attention" in k or "norm" in k or "feed_forward" in k:
                print(f"  {k} = {v}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
