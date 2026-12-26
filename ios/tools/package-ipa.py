#!/usr/bin/env python3
"""Adds the Gemini key to an unsigned IPA (the key is not in the repository or in CI).

    GEMINI_KEY=... python3 tools/package-ipa.py in.ipa out.ipa
"""
import os, sys, zipfile

key = os.environ["GEMINI_KEY"].strip().encode()
data = bytes((c ^ (0x5A + i * 7)) & 0xFF for i, c in enumerate(key))
src, dst = sys.argv[1:]
with zipfile.ZipFile(src) as a, zipfile.ZipFile(dst, "w", zipfile.ZIP_DEFLATED) as b:
    for e in a.infolist():
        if not e.filename.endswith("/folio.dat"):
            b.writestr(e, a.read(e))
    app = next(n for n in a.namelist() if n.endswith(".app/Info.plist") and n.count("/") == 2).rsplit("/", 1)[0]
    info = zipfile.ZipInfo(app + "/folio.dat")
    info.external_attr = 0o100644 << 16
    b.writestr(info, data)
