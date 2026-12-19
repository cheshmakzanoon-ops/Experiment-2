"""Check the Play draft and static graphics against the repository's publishing targets."""

from pathlib import Path
import re
import struct
import unittest
import zlib


DOCS = Path(__file__).resolve().parents[1] / "docs"


class PlayListingTest(unittest.TestCase):
    def test_listing_fits_console_fields(self):
        draft = (DOCS / "play-listing.md").read_text(encoding="utf-8")
        title = re.search(r"^\| App name \| ([^|]+) \|$", draft, re.MULTILINE)
        self.assertIsNotNone(title)
        self.assertTrue(0 < len(title.group(1).strip()) <= 30)
        for heading, limit in (("Short description", 80), ("Full description", 4000), ("Release notes draft", 500)):
            with self.subTest(heading=heading):
                _, marker, rest = draft.partition(f"## {heading}\n")
                self.assertTrue(marker)
                field = rest.partition("\n## ")[0].strip()
                self.assertTrue(field)
                self.assertLessEqual(len(field), limit)

    def test_store_png_headers(self):
        for name, width, height, colour_type in (
            ("icon-512.png", 512, 512, 6),  # 8 bits per channel, RGBA
            ("feature-graphic-1024x500.png", 1024, 500, 2),  # RGB without alpha
        ):
            with self.subTest(asset=name):
                with (DOCS / "store" / name).open("rb") as image:
                    header = image.read(33)
                self.assertEqual(header[:16], b"\x89PNG\r\n\x1a\n\0\0\0\rIHDR")
                self.assertEqual(struct.unpack(">IIBB", header[16:26]), (width, height, 8, colour_type))
                self.assertEqual(struct.unpack(">I", header[29:33])[0], zlib.crc32(header[12:29]))
