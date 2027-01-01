#!/usr/bin/env python3
"""Regenerates the Piper TTS voice table from huggingface.co/rhasspy/piper-voices:

    python3 -I tools/piper_voices.py

Pins the repo to its current commit and writes the url, size and sha256 of each voice's
.onnx and .onnx.json to shared/src/commonMain/composeResources/files/piper-voices.json,
plus a default voice per language: DEFAULTS, else the best quality in QUALITY order, then name.
Voices not phonemized by espeak and Japanese/Chinese voices are skipped.
"""

import hashlib
import json
import pathlib
import re
import time
import urllib.error
import urllib.parse
import urllib.request
from concurrent.futures import ThreadPoolExecutor

ROOT = pathlib.Path(__file__).resolve().parent.parent
TABLE = ROOT / "shared/src/commonMain/composeResources/files/piper-voices.json"
REPO = "rhasspy/piper-voices"
EXCLUDED = {"ja", "zh"}
QUALITY = ("high", "medium", "low", "x_low")
# Language code -> voice key overriding the QUALITY rule.
DEFAULTS = {}
NEXT = re.compile(r'<([^>]+)>; rel="next"')


def get(url):
    for attempt in range(6):
        try:
            with urllib.request.urlopen(urllib.request.Request(url, headers={"User-Agent": "fermata-piper"})) as r:
                return r.read(), r.headers.get("Link", "")
        except urllib.error.HTTPError as e:
            if e.code != 429 or attempt == 5:
                raise
            time.sleep(int(e.headers.get("retry-after", 2 ** attempt)))


def tree(rev):
    url, files = f"https://huggingface.co/api/models/{REPO}/tree/{rev}?recursive=true", {}
    while url:
        body, link = get(url)
        files |= {f["path"]: f for f in json.loads(body) if f["type"] == "file"}
        url = next(iter(NEXT.findall(link)), None)
    return files


def defaults(voices):
    best = {}
    for v in sorted(voices, key=lambda v: (QUALITY.index(v["quality"]), v["name"])):
        best.setdefault(v["lang"], v["key"])
    return best | {lang: key for lang, key in DEFAULTS.items() if lang in best}


def voice(rev, files, key, info):
    onnx = next(p for p in info["files"] if p.endswith(".onnx"))
    url = f"https://huggingface.co/{REPO}/resolve/{rev}/"
    blob = get(url + urllib.parse.quote(onnx) + ".json")[0]
    cfg = json.loads(blob)
    if cfg.get("phoneme_type", "espeak") != "espeak":
        return None
    ids = cfg.get("speaker_id_map") or info.get("speaker_id_map") or {}
    speakers = sorted(ids, key=ids.get) if info.get("num_speakers", 1) > 1 else []
    return {
        "key": key, "lang": info["language"]["code"], "name": info["name"], "quality": info["quality"],
        "speakers": speakers,
        "files": [
            {"url": url + urllib.parse.quote(onnx), "size": files[onnx]["size"], "sha256": files[onnx]["lfs"]["oid"]},
            {"url": url + urllib.parse.quote(onnx) + ".json", "size": len(blob), "sha256": hashlib.sha256(blob).hexdigest()},
        ],
    }


def main():
    rev = json.loads(get(f"https://huggingface.co/api/models/{REPO}")[0])["sha"]
    infos = json.loads(get(f"https://huggingface.co/{REPO}/resolve/{rev}/voices.json")[0])
    files = tree(rev)
    excluded = sorted(k for k, i in infos.items() if i["language"]["family"] in EXCLUDED)
    keys = sorted(infos.keys() - set(excluded))
    with ThreadPoolExecutor(max_workers=8) as ex:
        voices = dict(zip(keys, ex.map(lambda k: voice(rev, files, k, infos[k]), keys)))
    skipped = sorted(k for k, v in voices.items() if v is None)
    voices = [v for v in voices.values() if v]
    print(f"rev {rev}: {len(voices)} voices, {len({v['lang'] for v in voices})} languages")
    print(f"excluded languages ({len(excluded)}): {' '.join(excluded)}")
    print(f"skipped non-espeak ({len(skipped)}): {' '.join(skipped)}")
    lines = ",\n".join(json.dumps(v, separators=(",", ":")) for v in voices)
    TABLE.write_text(f'{{"voices":[\n{lines}\n],\n"defaults":{json.dumps(defaults(voices), separators=(",", ":"))}}}\n')


def check():
    v = lambda lang, name, q: {"key": f"{lang}-{name}-{q}", "lang": lang, "name": name, "quality": q}
    assert defaults([v("a", "z", "high"), v("a", "y", "x_low"), v("a", "x", "low"), v("b", "b", "x_low"),
                     v("b", "a", "x_low"), v("c", "m", "medium"), v("c", "a", "high")]) == \
        {"a": "a-z-high", "b": "b-a-x_low", "c": "c-a-high"}


if __name__ == "__main__":
    check()
    main()
