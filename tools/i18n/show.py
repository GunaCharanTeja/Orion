"""Prints texts from ids.tsv, FROM to TO (inclusive), with the file each is found in:  python tools/i18n/show.py 1 150"""
import json, sys
from pathlib import Path
here = Path(__file__).parent
where = {k: v[0].split(":")[0] for k, v in json.loads((here / "source.json").read_text(encoding="utf-8")).items()}
a, b = int(sys.argv[1]), int(sys.argv[2])
last = None
for line in (here / "ids.tsv").read_text(encoding="utf-8").splitlines():
    n, _, t = line.partition("\t")
    if a <= int(n) <= b:
        f = where.get(t.replace("\\n", "\n"))
        if f is None:
            continue  # no longer in the code
        if f != last:
            print(f"## {f}"); last = f
        print(f"{n}\t{t}")
