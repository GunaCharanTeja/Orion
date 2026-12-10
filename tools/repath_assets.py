#!/usr/bin/env python3
"""Rewrites the app data path built into the bundled archives for the com.orion.emu package.

The rootfs and a few libraries were built with /data/data/com.winlator.cmod/files/imagefs.
"com.orion.emu" is four characters shorter than "com.winlator.cmod", so inside files the old
text "com.winlator.cmod/" is replaced by "com.orion.emu/././": the same length (ELF string
tables stay valid) and the same directory. Symbolic link targets are rewritten without padding.

Paths with the older "com.winlator" package are left alone: no build of this app can reach
that folder, so nothing reads them successfully today.

The app build does not run this: it downloads the finished rootfs from the Orion-Extras
releases (app/build.gradle). This script is how that file and the tracked archives were made,
and how to make them again from a new upstream rootfs.

Usage:
  python tools/repath_assets.py imagefs   build-inputs/imagefs-upstream.tzst (downloaded and
                                          checked if missing) -> build-inputs/imagefs.tzst,
                                          to publish and pin in app/build.gradle
  python tools/repath_assets.py inplace   the tracked archives, in place (safe to run again)
Needs: pip install zstandard
"""
import hashlib
import io
import os
import sys
import tarfile
import urllib.request

import zstandard

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ASSETS = os.path.join(ROOT, "app", "src", "main", "assets")

OLD = b"com.winlator.cmod"
OLD_IN_FILE = b"com.winlator.cmod/"
NEW_IN_FILE = b"com.orion.emu/././"
OLD_LINK = "com.winlator.cmod"
NEW_LINK = "com.orion.emu"
assert len(OLD_IN_FILE) == len(NEW_IN_FILE)

IMAGEFS_URL = "https://github.com/GunaCharanTeja/Winlator-Extras/releases/download/Sd/imagefs.tzst"
IMAGEFS_SHA256 = "0c8c6c1c7653766323378f3294be6618392075bd354d50b2416a534a6e231620"

IN_PLACE = [
    "graphics_driver/wrapper.tzst",
    "pulseaudio.tzst",
    "alsa.tzst",
    "proton-11-arm64ec_container_pattern.tzst",
]


def sha256_of(path):
    digest = hashlib.sha256()
    with open(path, "rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            digest.update(block)
    return digest.hexdigest()


def repath(source, target):
    """Copies the archive source to target with the paths rewritten. Returns (files, hits, links)."""
    files = hits = links = 0
    part = target + ".part"
    compressor = zstandard.ZstdCompressor(level=15, threads=-1)
    with open(source, "rb") as raw_in, open(part, "wb") as raw_out:
        reader = zstandard.ZstdDecompressor().stream_reader(raw_in)
        with compressor.stream_writer(raw_out) as writer:
            with tarfile.open(fileobj=reader, mode="r|") as src, \
                    tarfile.open(fileobj=writer, mode="w|", format=tarfile.GNU_FORMAT) as dst:
                for member in src:
                    if member.issym() or member.islnk():
                        if OLD_LINK in member.linkname:
                            member.linkname = member.linkname.replace(OLD_LINK, NEW_LINK)
                            links += 1
                        dst.addfile(member)
                    elif member.isfile():
                        data = src.extractfile(member).read()
                        count = data.count(OLD)
                        if count:
                            if data.count(OLD_IN_FILE) != count:
                                raise SystemExit(f"{source}: {member.name} has the old name without a following '/'")
                            data = data.replace(OLD_IN_FILE, NEW_IN_FILE)
                            files += 1
                            hits += count
                        assert len(data) == member.size
                        dst.addfile(member, io.BytesIO(data))
                    else:
                        dst.addfile(member)
    if files or links or os.path.abspath(source) != os.path.abspath(target):
        os.replace(part, target)
    else:
        os.remove(part)
    return files, hits, links


def do_imagefs():
    source = os.path.join(ROOT, "build-inputs", "imagefs-upstream.tzst")
    if not os.path.exists(source):
        os.makedirs(os.path.dirname(source), exist_ok=True)
        print("Downloading imagefs.tzst...")
        urllib.request.urlretrieve(IMAGEFS_URL, source + ".part")
        os.replace(source + ".part", source)
    if sha256_of(source) != IMAGEFS_SHA256:
        raise SystemExit(f"Checksum mismatch for {source}")
    files, hits, links = repath(source, os.path.join(ROOT, "build-inputs", "imagefs.tzst"))
    print(f"imagefs.tzst: {files} files, {hits} paths, {links} links rewritten")


def do_inplace():
    for name in IN_PLACE:
        path = os.path.join(ASSETS, *name.split("/"))
        files, hits, links = repath(path, path)
        print(f"{name}: {files} files, {hits} paths, {links} links rewritten")


if __name__ == "__main__":
    steps = sys.argv[1:] or ["imagefs", "inplace"]
    for step in steps:
        {"imagefs": do_imagefs, "inplace": do_inplace}[step]()
