"""Fail closed on mismatched checkout, project/publication versions, channel or tag."""
import argparse
import re
import subprocess
from pathlib import Path

MODULES = {":ducklake-catalog", ":ducklake-test-corpus-replay", ":slt-format", ":jooq-custom-naming"}
PUBLISHED = MODULES - {":jooq-custom-naming"}
SHA = re.compile(r"[0-9a-f]{40}")
VERSION = re.compile(r"(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)(-SNAPSHOT)?")


def read_versions(path):
    with Path(path).open("rb") as source:
        data = source.read(65537)
    if len(data) > 65536:
        raise ValueError("publication version manifest exceeds 65536 bytes")
    versions = {}
    for line in data.decode("utf-8").splitlines():
        fields = line.split("\t")
        if len(fields) != 2 or not fields[0] or fields[0] in versions:
            raise ValueError("malformed/duplicate publication version record")
        versions[fields[0]] = fields[1]
    return versions


def validate_versions(versions, channel, ref):
    if set(k for k in versions if "@" not in k) != MODULES | {":"}:
        raise ValueError("root/module manifest is incomplete or contains unknown modules")
    version = versions[":"]
    if not VERSION.fullmatch(version):
        raise ValueError("root version is not an approved release/SNAPSHOT version")
    for key, value in versions.items():
        if value != version:
            raise ValueError(f"version mismatch at {key}: {value!r}, expected {version!r}")
        if "@" in key:
            module, publication = key.split("@", 1)
            if module not in PUBLISHED or not re.fullmatch(r"[A-Za-z0-9_.-]+", publication):
                raise ValueError("unknown module/publication in manifest")
    if any(not any(k.startswith(f"{m}@") for k in versions) for m in PUBLISHED):
        raise ValueError("a published module has no evaluated Maven publication")
    if channel == "snapshot":
        if not version.endswith("-SNAPSHOT") or ref != "refs/heads/main":
            raise ValueError("snapshots require a SNAPSHOT version on main")
    elif channel == "release":
        if version.endswith("-SNAPSHOT") or ref != f"refs/tags/v{version}":
            raise ValueError("release tag must equal v<root/module/publication version>")
    elif channel != "verify":
        raise ValueError("unknown publication channel")
    return version


def validate_checkout(revision, actual, resolved=None):
    if not SHA.fullmatch(actual):
        raise ValueError("checkout did not resolve to a full commit SHA")
    if SHA.fullmatch(revision):
        if revision != actual:
            raise ValueError("checkout differs from the requested SHA")
    elif revision.startswith("refs/tags/"):
        if resolved != actual:
            raise ValueError("checked out commit does not match the requested tag")
    else:
        raise ValueError("verification requires an immutable SHA or an explicit tag")
    return actual


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    versions = commands.add_parser("versions")
    versions.add_argument("--file", required=True)
    versions.add_argument("--channel", choices=("verify", "snapshot", "release"), required=True)
    versions.add_argument("--ref", required=True)
    checkout = commands.add_parser("checkout")
    checkout.add_argument("--revision", required=True)
    checkout.add_argument("--actual", required=True)
    args = parser.parse_args()
    try:
        if args.command == "versions":
            print(validate_versions(read_versions(args.file), args.channel, args.ref))
        else:
            resolved = None
            if args.revision.startswith("refs/tags/"):
                resolved = subprocess.check_output(
                    ["git", "rev-parse", "--verify", "--end-of-options", f"{args.revision}^{{commit}}"],
                    text=True,
                ).strip()
            print(validate_checkout(args.revision, args.actual, resolved))
    except (ValueError, UnicodeError, OSError, subprocess.CalledProcessError) as error:
        parser.exit(1, f"Publication preflight refused: {error}\n")


if __name__ == "__main__":
    main()
