"""Contract checks for hive-core/abi.

Run: python tests/check.py   (pip install -r tests/requirements.txt first)

Covers: examples against the JSON schemas, cross references the schemas cannot
express, the C header parses and its hive_cell_api layout is pinned.
Does not cover: the AIDL files (needs the Android aidl compiler) or a real C build.
"""
import json
import re
from pathlib import Path

from jsonschema import Draft202012Validator
from pycparser import CParser, c_ast

ROOT = Path(__file__).resolve().parent.parent

# Member order is part of the ABI: changing it must come with a HIVE_ABI_VERSION bump.
API_MEMBERS = [
    "struct_size", "abi_version", "cell_id", "cell_version",
    "init", "load", "get_av_info", "set_surface", "run_frame", "set_pad",
    "save_state", "load_state", "set_option", "set_paused", "reset",
    "flush_saves", "unload", "shutdown",
    "set_pointer",  # appended after v1: optional, hosts check struct_size before using it
    "next_disc",  # appended too (PlayStation disc swap)
]

# pycparser has no preprocessor, so the header's includes are replaced by this.
PRELUDE = (
    "typedef signed char int8_t; typedef unsigned char uint8_t;"
    "typedef short int16_t; typedef unsigned short uint16_t;"
    "typedef int int32_t; typedef unsigned int uint32_t;"
    "typedef long long int64_t; typedef unsigned long long uint64_t;"
    "typedef unsigned long size_t;\n"
)


def load(rel):
    return json.loads((ROOT / rel).read_text(encoding="utf-8"))


def schema_errors(schema, doc):
    return sorted(Draft202012Validator(schema).iter_errors(doc), key=lambda e: str(list(e.path)))


def validate(schema_rel, doc_rel):
    schema, doc = load(schema_rel), load(doc_rel)
    Draft202012Validator.check_schema(schema)
    errors = schema_errors(schema, doc)
    assert not errors, doc_rel + ": " + "; ".join(
        "/".join(map(str, e.path)) + ": " + e.message for e in errors
    )
    return schema, doc


def parse_header():
    text = (ROOT / "include" / "hive_abi.h").read_text(encoding="utf-8")
    abi = int(re.search(r"#define\s+HIVE_ABI_VERSION\s+(\d+)u", text).group(1))
    code = re.sub(r"/\*.*?\*/", "", text, flags=re.S)
    code = re.sub(r"#ifdef __cplusplus.*?#endif", "", code, flags=re.S)
    code = re.sub(r"^\s*#.*$", "", code, flags=re.M)
    code = code.replace("HIVE_EXPORT", "")
    return abi, CParser().parse(PRELUDE + code)


def struct_members(ast, typedef_name):
    for node in ast.ext:
        if isinstance(node, c_ast.Typedef) and node.name == typedef_name:
            return [d.name for d in node.type.type.decls]
    raise AssertionError("typedef not found: " + typedef_name)


def check_cross_refs(index, manifest, abi):
    companies = {c["id"] for c in index["companies"]}
    cells = {c["id"]: c for c in index["cells"]}
    for s in index["systems"]:
        assert s["company"] in companies, "system %s: unknown company" % s["id"]
        assert s["default_cell"] in cells, "system %s: unknown default_cell" % s["id"]
    for c in index["cells"]:
        versions = {v["version"] for v in c["versions"]}
        for channel, v in c["channels"].items():
            assert v in versions, "cell %s: channel %s points to missing %s" % (c["id"], channel, v)
    assert manifest["abi_version"] == abi, "manifest abi_version != HIVE_ABI_VERSION"
    assert manifest["id"] in cells, "manifest id not in index"
    assert manifest["version"] in {v["version"] for v in cells[manifest["id"]]["versions"]}
    known = {s["id"] for s in index["systems"]}
    assert set(manifest["systems"]) <= known, "manifest serves systems missing from the index"
    for s in index["systems"]:
        if s["default_cell"] == manifest["id"]:
            assert s["id"] in manifest["systems"], "default_cell does not serve " + s["id"]


def main():
    abi, ast = parse_header()
    assert struct_members(ast, "hive_cell_api") == API_MEMBERS, "hive_cell_api layout changed"
    assert any(isinstance(n, c_ast.Decl) and n.name == "hive_cell_entry" for n in ast.ext)

    manifest_schema, manifest = validate("manifest/cell-manifest.schema.json", "examples/example.manifest.json")
    _, index = validate("manifest/index.schema.json", "examples/example.index.json")
    check_cross_refs(index, manifest, abi)

    # The schema must reject bad input, otherwise the checks above prove nothing.
    assert schema_errors(manifest_schema, dict(manifest, id="Bad Id")), "bad id accepted"
    assert schema_errors(manifest_schema, dict(manifest, artifacts=[])), "empty artifacts accepted"
    print("ok: header, schemas, examples")


if __name__ == "__main__":
    main()
