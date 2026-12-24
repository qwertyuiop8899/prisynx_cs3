#!/usr/bin/env python3
"""Builds data/arcade_names.tsv (romset short name -> real titles) from the
libretro-database FBNeo / MAME DATs. Columns: short, then up to three distinct
names (FBNeo, MAME, MAME 2003-Plus), used by PriSynxGames for titles and covers."""
import re, sys, urllib.request, urllib.parse, os

BASE = "https://raw.githubusercontent.com/libretro/libretro-database/master/metadat/"
DATS = [
    "fbneo-member/FBNeo - Arcade Games.dat",
    "mame/MAME.dat",
    "mame-nonmerged/MAME 2003-Plus.dat",
]
GAME_RE = re.compile(r'game \(\s*name "((?:[^"\\]|\\.)*)"(.*?)\n\)', re.S)
ROM_RE = re.compile(r'rom \( name (\S+?)\.zip')


def parse(text):
    out = {}
    for m in GAME_RE.finditer(text):
        r = ROM_RE.search(m.group(2))
        if r:
            out.setdefault(r.group(1).lower(), m.group(1).replace('\\"', '"').strip())
    return out


def main():
    maps = []
    for d in DATS:
        url = BASE + urllib.parse.quote(d)
        text = urllib.request.urlopen(url, timeout=120).read().decode("utf-8", "replace")
        maps.append(parse(text))
    shorts = sorted(set().union(*maps))
    dest = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "data", "arcade_names.tsv")
    with open(dest, "w", encoding="utf-8") as f:
        for s in shorts:
            names = []
            for m in maps:
                n = m.get(s)
                if n and "\t" not in n and n not in names:
                    names.append(n)
            f.write("\t".join([s] + names) + "\n")
    print(len(shorts), "entries ->", os.path.normpath(dest), file=sys.stderr)


if __name__ == "__main__":
    main()
