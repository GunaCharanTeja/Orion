"""Collects the English texts the app shows, as the keys of its translation catalogs.

The app translates by English text (app/.../i18n/Tr.kt): a catalog is a JSON object {"English": "translation"}, and a text with
a value inside it is a template, {1} {2} standing for the values ("{1} of {2} cores"). This lists every string literal in the
Kotlin and Java sources that looks like something a person reads, with templates made out of ${...} and $name, into
tools/i18n/source.json (sorted, one key each, with where it is found). Literals that are names, paths, ids or log lines are
left out by their shape and by the call they sit in. Run:  python tools/i18n/extract.py
"""
import json, re, sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
SRC = ROOT / "app/src/main/java/com/orion/emu"
OUT = Path(__file__).with_name("source.json")

LITERAL = re.compile(r'"((?:[^"\\\n]|\\.)*)"')
# a line whose strings are not for the screen
# lines that are logging or code, never words for a person
# lines that are logging or code, never words for a person
SKIP_LINE = re.compile(
    r'\bLog\.|\bprintln\(|\.put\("|\.putExtra\(|\.getExtra\(|\bTAG\b|\bLogger\.|\blog\(|\bconst val\b|\.get\("|\.has\("|@Preview|\.edit\(\)|SharedPreferences'
)
# lines that use code next to their words (File(, Uri, when ... ->, == "x"): the words count when a person reads them, which
# is in the screens, or when the text is a whole sentence (the error and status messages that reach a toast or a dialog)
CODEY_LINE = re.compile(
    r'\bOption\(|\bgetString\(|\bthrow |Exception\(|\bcheck\(|\brequire\(|\berror\(|\.contains\("|\.startsWith\("|'
    r'\.endsWith\("|\.equals\("|== "|!= "|\bwhen\b.*->.*"\s*->|Regex\(|\.split\(|\.replace\(|\.format\(|\bFile\(|\bPath\b|\bUri\b|\.parse\(|JSONObject|\.getString\('
)
# files whose strings are debug output, formats for numbers, or protocol text
DEBUG_PLACES = ("hud/", "widget/", "contents/", "XServerDisplayActivity.java")
# code that has no words for a person: the Wine and X server core, protocols, build and debug helpers
SKIP_DIRS = {"xserver", "xconnector", "xenvironment", "winhandler", "inputcontrols", "math", "renderer", "debug", "core", "sysvshm", "container", "contentdialog"}
COUNTED = re.compile(r'counted\([^"\n]*?,\s*"([^"]+)",\s*"([^"]+)"\)')
FORMATTED = re.compile(r'String\.format\("((?:[^"\\\n]|\\.)*%[sd](?:[^"\\\n]|\\.)*)"')  # Java String.format("... %s ...", x)
WORD = re.compile(r"[A-Za-z]{2,}")
# words that look like labels but are protocol names, file formats or product names: never shown as Orion's own text
NOT_TEXT = {"'wght' 600", "Renderer", "Comments", "42 Orionis", "Theta Orionis", "Hatysa", "Mu Orionis", "Nu Orionis", "Xi Orionis", "Pi1 Orionis", "Pi2 Orionis", "Tabit", "Pi4 Orionis", "Pi5 Orionis", "Pi6 Orionis", "shader cache", "my games", "saved games", "Public", "Easy Anti-Cheat", "nProtect GameGuard", "English", "Unity", "Unreal Engine", "Source", "-screen-width {1} -screen-height {2} -screen-fullscreen 1", "-ResX={1} -ResY={2}", "program files", "program files (x86)", "gog games",
            "pen drive", "mass storage", "external drive", "card reader", "sd card", "micro sd", "memory card", "tf card", "Bannerlator", "Epic Games", "Offset", "Accept", "Authorization", "Orion", "Bearer {1}", "Etag", "Range", "charge counter", "Zink", "Vulkan", "Steam", "Wine vkd3d",
            "CPU {1}°", "CPU 00°", "GPU {1}°", "GPU 00°", "[Desktop Entry]\nName={1}\nExec=env WINEPREFIX=\"{2}\" wine {3}\nType=Application\nStartupNotify=true\n"}


def skip_string(text, i):
    """i is at an opening quote; returns the index after its closing quote, with nested ${...} and their strings stepped over."""
    n = len(text)
    i += 1
    while i < n and text[i] != '"':
        if text[i] == "\\":
            i += 2
        elif text.startswith("${", i):
            i = skip_braces(text, i + 2)
        elif text[i] == "\n":
            return i
        else:
            i += 1
    return i + 1


def skip_braces(text, j):
    """j is just after "${"; returns the index after the matching }."""
    depth = 1
    n = len(text)
    while j < n and depth:
        c = text[j]
        if c == '"':
            j = skip_string(text, j)
            continue
        if c == "{":
            depth += 1
        elif c == "}":
            depth -= 1
        j += 1
    return j


def literals(text, kotlin):
    """Every string literal of a source: (start, end, key, holes) with ${...} and $name as {1} {2} ... Comments and char literals are passed over."""
    n = len(text)
    i = 0
    while i < n:
        c = text[i]
        if text.startswith('"""', i):
            j = text.find('"""', i + 3)
            i = n if j < 0 else j + 3
        elif c == '"':
            start = i
            i += 1
            body = []
            holes = 0
            ok = True
            while i < n and text[i] != '"':
                ch = text[i]
                if ch == "\\":
                    body.append(text[i:i + 2]); i += 2
                elif kotlin and text.startswith("${", i):
                    holes += 1
                    body.append("{%d}" % holes)
                    i = skip_braces(text, i + 2)
                elif kotlin and ch == "$" and i + 1 < n and (text[i + 1].isalpha() or text[i + 1] == "_"):
                    holes += 1
                    body.append("{%d}" % holes)
                    i += 1
                    while i < n and (text[i].isalnum() or text[i] == "_"):
                        i += 1
                elif ch == "\n":
                    ok = False
                    break
                else:
                    body.append(ch); i += 1
            if ok and i < n:
                yield start, i + 1, "".join(body), holes
            i += 1
        elif c == "'":
            i += 4 if text.startswith("'\\", i) else 3
        elif text.startswith("//", i):
            j = text.find("\n", i)
            i = n if j < 0 else j
        elif text.startswith("/*", i):
            j = text.find("*/", i + 2)
            i = n if j < 0 else j + 2
        else:
            i += 1



def joined(text, kotlin):
    """The literals, with "a" + "b" written across lines made the one text it is at run time (the second's {n} follow the first's)."""
    pending = None  # [start, end, body, holes]
    for start, end, body, holes in literals(text, kotlin):
        if pending and re.fullmatch(r"\s*\+\s*", text[pending[1]:start]):
            if holes:
                body = re.sub(r"\{(\d+)\}", lambda m: "{%d}" % (int(m.group(1)) + pending[3]), body)
            pending = [pending[0], end, pending[2] + body, pending[3] + holes]
            continue
        if pending:
            yield pending[0], pending[2]
        pending = [start, end, body, holes]
    if pending:
        yield pending[0], pending[2]


def template(raw):
    return raw.replace('\\"', '"').replace("\\n", "\n").replace("\\t", " ").replace("\\$", "$").replace("\\\\", "\\")


TEMPLATES_KEPT = {"{1} min", "{1} ago", "{1} played", "{1} presets"}  # short whole phrases the rules below would take for code


def reads_like_text(key):
    if re.match(r"(query|mutation) |[yMdHhms\-: ]+$", key):  # a GraphQL query, a date pattern
        return False
    if key in TEMPLATES_KEPT or re.fullmatch(r"\{\d+\} [a-z]+( \{\d+\})?", key):  # "{1} backups", "{1} of {2}"
        return True
    if len(key) < 2 or len(key) > 400:
        return False
    plain = re.sub(r"\{\d+\}", "", key).strip()
    if not WORD.search(plain):
        return False
    if re.fullmatch(r"[A-Z0-9_ .:/+-]+", plain):  # SHORT_CAPS, versions, ids
        return False
    if re.search(r"[/\\]|\.(kt|java|json|xml|png|zip|tzst|exe|dll|so|txt|log)\b|https?://|^[a-z]+[A-Z]\w*$|^[a-z_]+$|^\w+\.\w+", plain):
        return False
    if "=" in plain and " " not in plain:
        return False
    if " " not in plain:
        # one word: a label is a capitalised word; an identifier, a CamelCase name or a lowercase token is not
        if not re.fullmatch(r"[A-Z\u00c0-\u024f][a-z\u00c0-\u024f]+[.!?:…]?", plain):
            return False
    if re.fullmatch(r"[MmLlHhVvCcSsQqTtAaZz0-9 ,.\-]+", plain) and re.search(r"\d", plain):  # svg path data
        return False
    if re.search(r"[a-z][A-Z][a-z]", plain) and " " not in plain:  # CamelCase
        return False
    if re.match(r"[a-z]+(-[a-z]+)+ ", plain) or re.match(r"[a-z]\w*\(", plain):  # a command line or a query
        return False
    # starts like a sentence or a label, not like a code word
    return bool(re.match(r"[A-Z0-9\u00c0-\u024f(\"'“]", plain)) or " " in plain


# the screens people see most come first, so a language that is only partly done still covers the main flows
FIRST = ["ingame/GameMenu", "ui/LibraryScreen", "ui/GameScreen", "ui/FirstStartScreen", "ui/SettingsScreen", "ui/PreferencesScreen", "ui/OrionApp",
         "ui/AddGameScreen", "ui/SteamScreen", "ui/EpicScreen", "ui/GogScreen", "ui/ContainersScreen", "ui/SetupScreen"]
IDS = Path(__file__).with_name("ids.tsv")


def freeze(found):
    """ids.tsv gives every text a number that never changes; a text new to the code gets the next one, one gone from it stays (stale)."""
    known = {}
    if IDS.exists():
        for line in IDS.read_text(encoding="utf-8").splitlines():
            number, _, text = line.partition("\t")
            known[text.replace("\\n", "\n")] = int(number)
    fresh = [k for k in found if k not in known]

    def rank(k):
        where = found[k][0]
        for i, f in enumerate(FIRST):
            if where.startswith(f + "."):
                return (i, where)
        return (len(FIRST), where)

    fresh.sort(key=rank)
    top = max(known.values(), default=0)
    for k in fresh:
        top += 1
        known[k] = top
    IDS.write_text("".join(f"{n}\t{k.replace(chr(10), '\\n')}\n" for k, n in sorted(known.items(), key=lambda kv: kv[1])), encoding="utf-8")
    print(f"ids.tsv: {len(known)} texts, {len(fresh)} new, {sum(1 for k in known if k not in found)} no longer in the code")


def main():
    found = {}
    for path in sorted(list(SRC.rglob("*.kt")) + list(SRC.rglob("*.java"))):
        rel = path.relative_to(SRC).as_posix()
        if rel.split("/")[0] in SKIP_DIRS or rel.startswith("i18n/"):
            continue
        text = path.read_text(encoding="utf-8", errors="ignore")
        lines = text.split("\n")
        starts = []
        at = 0
        for line in lines:
            starts.append(at)
            at += len(line) + 1
        import bisect
        for offset, raw in joined(text, path.suffix == ".kt"):
            number = bisect.bisect_right(starts, offset)
            line = lines[number - 1]
            if line.lstrip().startswith(("import ", "package ")) or SKIP_LINE.search(line):
                continue
            key = template(raw)
            if CODEY_LINE.search(line):
                plain = re.sub(r"\{\d+\}", "", key)
                sentence = len(plain.split()) >= 3 and not rel.startswith(DEBUG_PLACES)
                if not (rel.startswith(("ui/", "ingame/")) or sentence):
                    continue
            if CODEY_LINE.search(line):
                plain = re.sub(r"\{\d+\}", "", key)
                sentence = len(plain.split()) >= 3 and not rel.startswith(DEBUG_PLACES)
                if not (rel.startswith(("ui/", "ingame/")) or sentence):
                    continue
            if reads_like_text(key) and key not in NOT_TEXT and not re.fullmatch(r"\S+ \([A-Z][A-Za-z ]+\)", key):
                found.setdefault(key, []).append(f"{rel}:{number}")
        # String.format("... %s ...") in Java: the %s places are {1} {2} ... like a Kotlin template
        for m in FORMATTED.finditer(text):
            holes = iter(range(1, 20))
            key = re.sub(r"%[sd]", lambda _: "{%d}" % next(holes), template(m.group(1)))
            if reads_like_text(key):
                found.setdefault(key, []).append(f"{rel}:{bisect.bisect_right(starts, m.start())}")
        # counted(n, "file", "files") makes the phrases "1 file" and "{1} files"
        for m in COUNTED.finditer(text):
            number = bisect.bisect_right(starts, m.start())
            for key in (f"1 {m.group(1)}", "{1} " + m.group(2)):
                found.setdefault(key, []).append(f"{rel}:{number}")
    keys = sorted(found, key=lambda k: (k.lower(), k))
    OUT.write_text(json.dumps({k: found[k][:3] for k in keys}, ensure_ascii=False, indent=1), encoding="utf-8")
    freeze(found)
    templates = sum(1 for k in keys if "{" in k)
    print(f"{len(keys)} texts ({templates} templates) from {sum(len(v) for v in found.values())} places -> {OUT.relative_to(ROOT)}")


if __name__ == "__main__":
    sys.exit(main())
