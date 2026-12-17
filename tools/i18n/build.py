"""Builds app/src/main/assets/i18n/<code>.json from ids.tsv and lang/<code>.tsv, and checks every translation.

A lang file has one line per text:  <id>|<translation>  (a newline inside a text is written \\n). A text left out stays English.
Checked: the id exists, the {1} {2} values are all there and no others, spaces at the ends are as in English, nothing is empty.
Run:  python tools/i18n/build.py
"""
import json, re, sys
from pathlib import Path

HERE = Path(__file__).parent
OUT = HERE.parents[1] / "app/src/main/assets/i18n"
HOLE = re.compile(r"\{\d+")  # a value {1} or a counted word {1?...}: compared by the numbers they stand for


def load_ids():
    ids = {}
    for line in (HERE / "ids.tsv").read_text(encoding="utf-8").splitlines():
        n, _, t = line.partition("\t")
        ids[int(n)] = t.replace("\\n", "\n")
    return ids


CJK = "\u3040-\u30ff\u3400-\u9fff\uff00-\uffef\u3000-\u303f"


def typography(code, t):
    """Chinese and Japanese set their punctuation full-width next to their own characters; \\u200c in a file is the Persian half-space."""
    t = t.replace("\\u200c", "\u200c")
    if code in ("zh", "ja"):
        t = re.sub(f"(?<=[{CJK}])[:](?!//)", "\uff1a", t)
        t = re.sub(f"(?<=[{CJK}])[,]", "\uff0c", t)
        t = re.sub(f"(?<=[{CJK}])[;]", "\uff1b", t)
        t = re.sub(f"(?<=[{CJK}])[!]", "\uff01", t)
        t = re.sub(f"(?<=[{CJK}])[?]", "\uff1f", t)
        # a bracket that opens right after Chinese or Japanese (or at the start) is full-width, and so is its pair
        def pair(m):
            return "\uff08" + m.group(1) + "\uff09"
        t = re.sub(f"(?:(?<=[{CJK}])|(?<![^])|(?<=[：，；。]))\\(([^()]*)\\)", pair, t)
    return t


def main():
    ids = load_ids()
    OUT.mkdir(parents=True, exist_ok=True)
    problems = 0
    for path in sorted((HERE / "lang").glob("*.tsv")):
        code = path.stem
        catalog = {}
        for number, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
            if not line.strip() or line.startswith("#"):
                continue
            m = re.match(r"(\d+)[\t|](.*)$", line)
            if not m:
                print(f"{code}:{number}: no id"); problems += 1; continue
            n, t = int(m.group(1)), m.group(2)
            if n not in ids:
                print(f"{code}:{number}: id {n} is not in ids.tsv"); problems += 1; continue
            english = ids[n]
            t = typography(code, t.replace("\\n", "\n"))
            core = t.strip()
            if not core:
                print(f"{code}:{n}: empty"); problems += 1; continue
            # the spaces at the ends are part of the key (a piece that is joined to another)
            lead = english[: len(english) - len(english.lstrip())]
            tail = english[len(english.rstrip()):]
            t = lead + core + tail
            if sorted(HOLE.findall(english)) != sorted(HOLE.findall(t)):
                print(f"{code}:{n}: values differ: {HOLE.findall(english)} vs {HOLE.findall(t)}  [{english[:50]}]"); problems += 1; continue
            if n in (seen := catalog.setdefault("__seen__", set())):
                print(f"{code}:{n}: given twice"); problems += 1
            seen.add(n)
            if t != english:
                catalog[english] = t
        catalog.pop("__seen__", None)
        if not catalog:  # a language not begun is not offered
            (OUT / f"{code}.json").unlink(missing_ok=True)
            continue
        (OUT / f"{code}.json").write_text(json.dumps(catalog, ensure_ascii=False, separators=(",", ":")), encoding="utf-8")
        got = len(catalog)
        print(f"{code}: {got} of {len(ids)} texts ({100 * got // len(ids)} %) -> {code}.json, {(OUT / f'{code}.json').stat().st_size // 1024} KB")
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main())
