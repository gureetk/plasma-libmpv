"""Prints the threads of a debuggerd -b report that are in mpv, FFmpeg or a decoder, or the main ones."""
import re, sys
text = open(sys.argv[1], errors="replace").read()
threads = re.split(r'\n(?="[^"\n]*" sysTid=)', text)
shown = 0
for t in threads:
    lines = [l.rstrip() for l in t.splitlines()]
    head = lines[0]
    if not re.search(r"libmpv|libplayer|libav|MediaCodec|mediandk|ndk_translation|libEGL|libGLES", t) and "plasma" not in head and "Instr" not in head:
        continue
    print(head)
    for l in lines[1:]:
        if l.strip().startswith("#"):
            print("  " + re.sub(r"\s+pc [0-9a-f]+\s+", " ", l.strip())[:170])
    shown += 1
print(shown, "of", len(threads), "threads")
