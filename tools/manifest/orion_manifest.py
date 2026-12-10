#!/usr/bin/env python3
"""Keys and signatures for Orion's list of downloads (the manifest).

The app trusts a manifest only when it is signed with a key whose public half is built into the app. The signing
key must stay OFF the build server and off the repository: keep it on a hardware token or an encrypted drive, with
a second copy somewhere else, and sign releases by hand.

    python orion_manifest.py keygen  <name> <folder>          make a key pair; prints the public key to build in
    python orion_manifest.py sign    <manifest.json> <key.pem> <name> <out.json>
    python orion_manifest.py verify  <out.json> <public.pem>  check a signed file the way the app does
    python orion_manifest.py hash    <file>...                 sha256 and size, to write into the manifest

Needs the openssl program. The signature is ECDSA with P-256 and SHA-256 (what every Android version has), over the
manifest exactly as it is; the file that is published holds the manifest and the signature together.
"""
import base64
import hashlib
import json
import os
import subprocess
import sys
import tempfile


def openssl(*args, data=None):
    done = subprocess.run(["openssl", *args], input=data, capture_output=True)
    if done.returncode != 0:
        sys.exit("openssl failed: " + done.stderr.decode(errors="replace").strip())
    return done.stdout


def keygen(name, folder):
    os.makedirs(folder, exist_ok=True)
    key = os.path.join(folder, name + ".key.pem")
    if os.path.exists(key):
        sys.exit(key + " is already there; it is not overwritten")
    openssl("ecparam", "-genkey", "-name", "prime256v1", "-noout", "-out", key)
    pub = openssl("ec", "-in", key, "-pubout", "-outform", "DER")
    with open(os.path.join(folder, name + ".pub.pem"), "wb") as f:
        f.write(openssl("ec", "-in", key, "-pubout"))
    print("private key:", key, "(keep it secret; never commit it)")
    print("public key to build into the app, under the name", name)
    print(base64.b64encode(pub).decode())


def sign(manifest, key, name, out):
    with open(manifest, "rb") as f:
        payload = f.read()
    json.loads(payload)  # it must be a manifest that reads
    signature = openssl("dgst", "-sha256", "-sign", key, data=payload)
    envelope = {
        "key": name,
        "signature": base64.b64encode(signature).decode(),
        "payload": base64.b64encode(payload).decode(),
    }
    with open(out, "w") as f:
        json.dump(envelope, f)
    print("signed", out, "with", name)


def verify(signed, public):
    with open(signed) as f:
        envelope = json.load(f)
    payload = base64.b64decode(envelope["payload"])
    signature = base64.b64decode(envelope["signature"])
    with tempfile.TemporaryDirectory() as folder:
        sig = os.path.join(folder, "sig")
        with open(sig, "wb") as f:
            f.write(signature)
        print(openssl("dgst", "-sha256", "-verify", public, "-signature", sig, data=payload).decode().strip())


def hashes(files):
    for path in files:
        digest = hashlib.sha256()
        with open(path, "rb") as f:
            for block in iter(lambda: f.read(1 << 20), b""):
                digest.update(block)
        print(json.dumps({"file": os.path.basename(path), "size": os.path.getsize(path), "sha256": digest.hexdigest()}))


if __name__ == "__main__":
    args = sys.argv[1:]
    commands = {"keygen": (keygen, 2), "sign": (sign, 4), "verify": (verify, 2)}
    if args and args[0] == "hash" and len(args) > 1:
        hashes(args[1:])
    elif args and args[0] in commands and len(args) == commands[args[0]][1] + 1:
        commands[args[0]][0](*args[1:])
    else:
        sys.exit(__doc__)
