#!/usr/bin/env python3
"""Publishes Orion's system packs and the signed list of them (the manifest) to Cloudflare R2.

    python -I publish.py --channel dev --base-url <https://.../base-path> --key <signing key.pem> --key-name dev [--upload]

What it does:
  1. reads every pack in packs/ (see packs.json for which are required, which hold Microsoft files, and versions),
  2. works out each one's sha256, size and unpacked size (cached in packs/.cache.json, so a rerun is quick),
  3. with --upload, puts each pack in its R2 bucket under a name that holds its hash, so that a published name never
     changes its content and servers may keep it for ever,
  4. writes the manifest, signs it (orion_manifest.py) and with --upload puts it in the app bucket.

--base-url is where the buckets are served from: <base-url>/<bucket>/<object>, with bucket one of app, base, ms.
For tests it holds a secret; it is never printed. Needs wrangler (logged in) and the python zstandard module.

GitHub as the first address (the way DroidDeck hosts its parts): add --github-repo owner/name. Each pack is then also
a release asset of the tag packs-<system level> in that repo (--github-ms-repo puts the Microsoft ones in a repo of
their own), and the manifest lists the GitHub address first and the R2 one second, so that a phone that cannot reach
one tries the other. With --upload this needs the gh tool (logged in); without --base-url only GitHub is listed.
"""
import argparse
import hashlib
import json
import os
import shutil
import subprocess
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, "..", ".."))
PACKS = os.path.join(ROOT, "packs")
BUCKETS = {"base": "orion-base", "ms": "orion-ms", "app": "orion-app"}


def sh(*args, **kw):
    done = subprocess.run(list(args), capture_output=True, **kw)
    if done.returncode != 0:
        sys.exit("failed: %s\n%s" % (" ".join(args[:4]), done.stderr.decode(errors="replace")[-600:]))
    return done.stdout


def unpacked_size(path):
    import zstandard
    total = 0
    with open(path, "rb") as f, zstandard.ZstdDecompressor().stream_reader(f) as reader:
        while True:
            block = reader.read(1 << 20)
            if not block:
                return total
            total += len(block)


def measure(rel, cache):
    path = os.path.join(PACKS, rel)
    stat = os.stat(path)
    key = "%d:%d" % (stat.st_size, int(stat.st_mtime))
    hit = cache.get(rel)
    if hit and hit["key"] == key:
        return hit
    digest = hashlib.sha256()
    with open(path, "rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            digest.update(block)
    entry = {"key": key, "size": stat.st_size, "sha256": digest.hexdigest(), "unpacked": unpacked_size(path)}
    cache[rel] = entry
    return entry


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--channel", required=True)
    parser.add_argument("--base-url", default="")
    parser.add_argument("--github-repo", default="", help="owner/name that holds the packs as release assets")
    parser.add_argument("--github-ms-repo", default="", help="owner/name for the Microsoft packs; default is --github-repo")
    parser.add_argument("--key", required=True)
    parser.add_argument("--key-name", required=True)
    parser.add_argument("--upload", action="store_true")
    parser.add_argument("--out", default=os.path.join(ROOT, "build", "manifest"))
    args = parser.parse_args()

    config = json.load(open(os.path.join(HERE, "packs.json")))
    cache_file = os.path.join(PACKS, ".cache.json")
    cache = json.load(open(cache_file)) if os.path.exists(cache_file) else {}
    done_file = os.path.join(PACKS, ".uploaded.json")
    uploaded = set(json.load(open(done_file))) if os.path.exists(done_file) else set()
    wrangler = shutil.which("wrangler")
    gh = shutil.which("gh")
    if not args.base_url and not args.github_repo:
        sys.exit("give --base-url, --github-repo or both")
    if args.upload and args.base_url and not wrangler:
        sys.exit("wrangler is not installed")
    if args.upload and args.github_repo and not gh:
        sys.exit("gh is not installed")

    rels = []
    for folder, _, files in os.walk(PACKS):
        for name in files:
            if name.endswith(".tzst"):
                rels.append(os.path.relpath(os.path.join(folder, name), PACKS).replace(os.sep, "/"))
    wine_files = {w["file"] for w in config.get("wines", [])} | {w["prefix"] for w in config.get("wines", []) if w.get("prefix")}
    rels = sorted(r for r in rels if r not in config["skip"])
    missing = [r for r in config["required"] + sorted(wine_files) if r not in rels]
    if missing:
        sys.exit("required packs are not in packs/: " + ", ".join(missing))

    entries = []
    for rel in rels:
        info = measure(rel, cache)
        json.dump(cache, open(cache_file, "w"))
        bucket = "ms" if any(rel == m or (m.endswith("/") and rel.startswith(m)) for m in config["microsoft"]) else "base"
        name = "%s-%s.tzst" % (rel[:-len(".tzst")], info["sha256"][:8])
        entries.append((rel, bucket, name, info))
        print("%-58s %10d  %s" % (rel, info["size"], bucket))

    release = "packs-%d" % config["level"]

    def repo_of(bucket):
        return (args.github_ms_repo or args.github_repo) if bucket == "ms" else args.github_repo

    def asset_name(name):
        # release assets are flat: a folder in a pack's name becomes part of the file name
        return name.replace("/", "_")

    if args.upload:
        for rel, bucket, name, info in entries:
            if args.base_url:
                tag = "%s/%s" % (bucket, name)
                if tag not in uploaded:
                    print("uploading", tag)
                    sh(wrangler, "r2", "object", "put", "%s/%s" % (BUCKETS[bucket], name), "--file", os.path.join(PACKS, rel),
                       "--content-type", "application/zstd", "--remote")
                    uploaded.add(tag)
                    json.dump(sorted(uploaded), open(done_file, "w"))
            if args.github_repo:
                repo = repo_of(bucket)
                tag = "github:%s/%s/%s" % (repo, release, name)
                if tag not in uploaded:
                    print("uploading", tag)
                    # the release is made once; a rerun finds it there
                    subprocess.run([gh, "release", "create", release, "--repo", repo, "--title", release,
                                    "--notes", "System packs of Orion, level %d" % config["level"]], capture_output=True)
                    link = os.path.join(PACKS, rel)
                    sh(gh, "release", "upload", release, "%s#%s" % (link, asset_name(name)), "--repo", repo, "--clobber")
                    uploaded.add(tag)
                    json.dump(sorted(uploaded), open(done_file, "w"))

    base = args.base_url.rstrip("/")
    versions = config.get("versions", {})
    by_rel = {rel: (bucket, name, info) for rel, bucket, name, info in entries}

    def addresses(bucket, name):
        """GitHub first, then R2: the downloader tries them in this order."""
        urls = []
        if args.github_repo:
            urls.append("https://github.com/%s/releases/download/%s/%s" % (repo_of(bucket), release, asset_name(name)))
        if base:
            urls.append("%s/%s/%s" % (base, bucket, name))
        return urls

    def asset(rel):
        bucket, name, info = by_rel[rel]
        return {"urls": addresses(bucket, name), "size": info["size"], "sha256": info["sha256"], "unpacked": info["unpacked"]}

    parts = []
    for wine in config.get("wines", []):
        part = {"type": wine["type"], "name": wine["name"], "code": wine["code"], "standard": wine.get("standard", False),
                "changes": wine.get("changes", ""), **asset(wine["file"])}
        if wine.get("prefix"):
            part["prefix"] = asset(wine["prefix"])
        parts.append(part)
    for comp in config.get("components", []):
        parts.append({"type": comp["type"], "name": comp["name"], "code": comp["code"], "standard": comp.get("standard", False),
                      "changes": comp.get("changes", ""), **asset(comp["file"])})
    infos = config.get("info", {})
    manifest = {
        "level": 1,
        "serial": int(time.time()),
        "channel": args.channel,
        "issued": int(time.time() * 1000),
        "expires": 0,
        "base": {
            "level": config["level"],
            "packs": [
                {
                    "id": rel,
                    "version": versions.get(rel, versions.get("default", 1)),
                    "optional": rel not in config["required"],
                    "size": info["size"],
                    "sha256": info["sha256"],
                    "unpacked": info["unpacked"],
                    "urls": addresses(bucket, name),
                    **{k: v for k, v in (infos.get(rel, {})).items() if v},
                }
                for rel, bucket, name, info in entries
                if rel not in wine_files
            ],
        },
        "parts": parts,
    }
    os.makedirs(args.out, exist_ok=True)
    plain = os.path.join(args.out, args.channel + ".manifest.json")
    signed = os.path.join(args.out, args.channel + ".json")
    json.dump(manifest, open(plain, "w"), indent=1)
    sh(sys.executable, "-I", os.path.join(HERE, "orion_manifest.py"), "sign", plain, args.key, args.key_name, signed)
    if args.upload:
        if args.base_url:
            sh(wrangler, "r2", "object", "put", "orion-app/manifest/%s.json" % args.channel, "--file", signed,
               "--content-type", "application/json", "--remote")
            print("manifest uploaded: manifest/%s.json (serial %d)" % (args.channel, manifest["serial"]))
        else:
            print("manifest written; put it where the app looks for it (a file in the repo's main branch):", signed)
    else:
        print("manifest written (not uploaded):", signed)


if __name__ == "__main__":
    main()
