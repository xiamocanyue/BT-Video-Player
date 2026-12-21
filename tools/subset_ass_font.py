"""Create the offline ASS fallback with Python 3 and fonttools==4.59.2 and cffsubr==0.4.0.

Pass the original NotoSansCJKsc-Regular.otf and an output path as arguments.
This is a maintainer tool only. Android builds use the checked-in subset.
"""
import hashlib
from pathlib import Path
import sys

import cffsubr
from fontTools import subset
from fontTools.ttLib import TTFont

source, output = map(Path, sys.argv[1:])
source_sha256 = "2c76254f6fc379fddfce0a7e84fb5385bb135d3e399294f6eeb6680d0365b74b"
if hashlib.sha256(source.read_bytes()).hexdigest() != source_sha256:
    raise SystemExit("Unexpected input font. See the pinned source in subtitle-fonts/NOTICE.txt.")

font = TTFont(source, recalcTimestamp=False)
options = subset.Options()
options.hinting = False
options.layout_features = []
options.name_IDs = [0, 1, 2, 3, 4, 5, 6, 13, 14]
subsetter = subset.Subsetter(options=options)
subsetter.populate(unicodes=set(range(0x20, 0x0250)) | set(range(0x2000, 0x2070))
                   | set(range(0x3000, 0x3100)) | set(range(0x4E00, 0xA000))
                   | set(range(0xFF01, 0xFFF0)))
subsetter.subset(font)

family = "BT Subtitle Han"
ps_name = "BTSubtitleHan-Regular"
names = {1: family, 3: "2.004;" + ps_name, 4: family, 6: ps_name}
for record in font["name"].names:
    if record.nameID in names:
        record.string = names[record.nameID].encode(record.getEncoding())
cff = font["CFF "].cff
cff.fontNames = [ps_name]
top = cff.topDictIndex[0]
top.FamilyName = top.FullName = family
for index, entry in enumerate(top.FDArray):
    entry.FontName = ps_name + "-" + str(index)
cffsubr.subroutinize(font)
font.save(output)
print(len(font.getBestCmap()), "characters,", output.stat().st_size, "bytes")
if output.stat().st_size > 5_000_000:
    raise SystemExit("Font exceeds the 5 MB budget")
