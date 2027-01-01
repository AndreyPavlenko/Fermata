#!/usr/bin/env python3
"""Regenerates the subtitle translator's model table from the public, prebuilt
CTranslate2 Opus-MT models huggingface.co/gaudi/opus-mt-<pair>-ctranslate2,
found by searching the HF API, plus the repos in REPOS:

    python3 -I tools/opusmt_models.py

Pins each repo to its current commit and writes the size and sha256 of the
files the translator needs to shared/src/commonMain/composeResources/files/opusmt-models.json.
A multilingual target model lists the token selecting each target language.
Repos missing a required file, group sources, group targets without known
tokens, deprecated codes and same-language pairs are skipped.
"""

import hashlib
import json
import pathlib
import re
import time
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor

ROOT = pathlib.Path(__file__).resolve().parent.parent
TABLE = ROOT / "shared/src/commonMain/composeResources/files/opusmt-models.json"
FILES = ("config.json", "model.bin", "shared_vocabulary.json", "source.spm", "target.spm")
TARGET_TOKENS = {
    "af": ">>afr<<", "be": ">>bel<<", "bg": ">>bul<<", "bs": ">>bos_Latn<<", "cs": ">>ces<<", "de": ">>deu<<",
    "et": ">>est<<", "fi": ">>fin<<", "fy": ">>fry<<", "hr": ">>hrv<<", "hsb": ">>hsb<<", "hu": ">>hun<<",
    "lb": ">>ltz<<", "mk": ">>mkd<<", "nl": ">>nld<<", "pl": ">>pol<<", "ru": ">>rus<<", "sl": ">>slv<<",
    "sr": ">>srp_Cyrl<<", "uk": ">>ukr<<", "yi": ">>yid<<",
}
# ISO 639-5 language groups: usable only as a target listing TARGET_TOKENS.
GROUPS = set(
    "afa alv art bat bnt cau ccs cel cpf cpp cus dra euq fiu gem gmq gmw grk iir inc ine itc mkh mul nic phi pqe roa"
    " sal sem sla taw trk urj zle zls zlw".split()
)
# Deprecated codes duplicating another model's language.
ALIASES = {"jap", "run"}
REPOS = {"de-zle": "AndreyPavlenko/opus-mt-tc-big-de-zle-ctranslate2"}
SEARCH = "https://huggingface.co/api/models?author=gaudi&search=opus-mt-&limit=100"
PAIR = re.compile(r"gaudi/opus-mt-([a-z]+-[a-z]+)-ctranslate2")
NEXT = re.compile(r'<([^>]+)>; rel="next"')


def get(url):
    for attempt in range(6):
        try:
            with urllib.request.urlopen(urllib.request.Request(url, headers={"User-Agent": "fermata-opusmt"})) as r:
                return r.read(), r.headers.get("Link", "")
        except urllib.error.HTTPError as e:
            if e.code != 429 or attempt == 5:
                raise
            time.sleep(int(e.headers.get("retry-after", 2 ** attempt)))


def discover():
    url, repos = SEARCH, {}
    while url:
        body, link = get(url)
        for m in json.loads(body):
            if p := PAIR.fullmatch(m["id"]):
                repos[p[1]] = m["id"]
        url = next(iter(NEXT.findall(link)), None)
    return repos


def usable(pair):
    src, tgt = pair.split("-")
    return src != tgt and src not in GROUPS | ALIASES and tgt not in ALIASES


def model(repo):
    info = json.loads(get(f"https://huggingface.co/api/models/{repo}")[0])
    rev = info["sha"]
    tree = {f["path"]: f for f in json.loads(get(f"https://huggingface.co/api/models/{repo}/tree/{rev}")[0])}
    if not all(name in tree for name in FILES):
        return None
    files, blobs = {}, {}
    for name in FILES:
        f = tree[name]
        lfs = f.get("lfs")
        if lfs:
            sha = lfs["oid"]
        else:
            blobs[name] = get(f"https://huggingface.co/{repo}/resolve/{rev}/{name}")[0]
            sha = hashlib.sha256(blobs[name]).hexdigest()
        files[name] = [f["size"], sha]
    vocab = blobs.get("shared_vocabulary.json", b"").decode()
    targets = {lang: tok for lang, tok in TARGET_TOKENS.items() if f'"{tok}"' in vocab}
    if repo.rsplit("-", 2)[-2] in GROUPS and not targets:
        return None
    return {"repo": repo, "rev": rev, "files": files, **({"targets": targets} if targets else {})}


def main():
    repos = {p: r for p, r in (discover() | REPOS).items() if usable(p)}
    with ThreadPoolExecutor(max_workers=4) as ex:
        models = dict(zip(repos, ex.map(model, repos.values())))
    skipped = [p for p, m in models.items() if m is None]
    if skipped:
        print(f"skipped (missing files or targets): {' '.join(sorted(skipped))}")
    table = {p: m for p, m in sorted(models.items()) if m}
    TABLE.write_text(json.dumps(table, separators=(",", ":")) + "\n")


if __name__ == "__main__":
    main()
