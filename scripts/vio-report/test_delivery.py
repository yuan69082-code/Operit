"""Synthetic PDF fixtures only. No user documents or online services."""
import hashlib
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

import pymupdf

from delivery import compare


class Delivery(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.original = Path(work.name) / "original.pdf"
        self.download = Path(work.name) / "download.pdf"
        self.audit = Path(work.name) / "audit.json"
        with pymupdf.open() as doc:
            doc.new_page(width=220, height=300)
            doc.new_page(width=220, height=300)
            page = doc[0]
            for y in (40, 80):
                page.insert_text((20, y), "Same destination")
                page.insert_link({"kind": pymupdf.LINK_GOTO, "from": pymupdf.Rect(20, y-12, 120, y),
                                  "page": 1, "to": pymupdf.Point(0, 10)})
            page.insert_link({"kind": pymupdf.LINK_URI, "from": pymupdf.Rect(20, 110, 120, 130),
                              "uri": "https://example.org/a"})
            doc.save(self.original)
        data = self.original.read_bytes()
        self.audit.write_text(json.dumps({"pdf_sha256": hashlib.sha256(data).hexdigest()}))
        self.download.write_bytes(data)

    def run_cli(self, expected):
        args = [sys.executable, "-B", str(Path(__file__).with_name("delivery.py")),
                str(self.original), str(self.download), "--audit", str(self.audit)]
        run = subprocess.run(args, capture_output=True, text=True)
        self.assertEqual(run.returncode, expected, run.stderr)
        return json.loads(run.stdout)

    def test_incremental_metadata_and_identity(self):
        self.assertTrue(compare(self.original, self.download, self.audit)["byte_identical"])
        with pymupdf.open(self.download) as doc:
            doc.set_metadata({"subject": "incremental metadata test"})
            doc.saveIncr()
        original, download = self.original.read_bytes(), self.download.read_bytes()
        self.assertTrue(download.startswith(original))
        result = self.run_cli(0)
        self.assertTrue(result["ok"])
        self.assertFalse(result["byte_identical"])
        self.assertGreater(result["appended_bytes"], 0)
        self.assertEqual(result["delivered"]["sha256"], hashlib.sha256(download).hexdigest())
        self.assertEqual(result["generated"]["sha256"], hashlib.sha256(original).hexdigest())
        self.assertEqual(result["pages"][0]["delivered"]["links"], 3)
        self.assertEqual(len(result["pages"]), 2)
        self.assertEqual((self.original.read_bytes(), self.download.read_bytes()), (original, download))

    def test_pinned_delivery_hash_is_independent_of_local_hash(self):
        with pymupdf.open(self.download) as doc:
            doc.embfile_add("Content Credentials", b"synthetic attachment for filename test only")
            doc.saveIncr()
        pin = hashlib.sha256(self.download.read_bytes()).hexdigest()
        result = compare(self.original, self.download, self.audit, pin.upper())
        self.assertTrue(result["ok"])
        self.assertTrue(result["delivered_sha256_checked"])
        self.assertTrue(result["delivered"]["content_credentials_named_attachment"])
        self.assertFalse(result["generated"]["content_credentials_named_attachment"])
        wrong = compare(self.original, self.download, self.audit, result["generated"]["sha256"])
        self.assertFalse(wrong["ok"])
        self.assertIn("交付稿", wrong["errors"][0])

    def test_reject_wrong_original_and_unreadable_download(self):
        self.download.write_bytes(b"not a pdf")
        self.assertFalse(self.run_cli(1)["ok"])
        self.audit.write_text('{"pdf_sha256":"wrong"}')
        self.assertIn("SHA-256", self.run_cli(1)["errors"][0])

    def test_invisible_link_changes(self):
        for change in ("missing", "duplicated", "moved", "new_location", "new_page", "new_uri"):
            with self.subTest(change=change):
                self.download.write_bytes(self.original.read_bytes())
                with pymupdf.open(self.download) as doc:
                    page = doc[0]
                    links = page.get_links()
                    link = links[-1] if change == "new_uri" else links[0]
                    if change == "missing":
                        page.delete_link(link)
                    elif change == "duplicated":
                        page.insert_link({k: v for k, v in link.items() if k not in ("id", "xref")})
                    else:
                        if change == "moved":
                            link["from"] = pymupdf.Rect(60, 40, 120, 51)
                        elif change == "new_location":
                            link["to"] = pymupdf.Point(0, 77)
                        elif change == "new_page":
                            link["page"] = 0
                        else:
                            link["uri"] = "https://example.org/b"
                        page.update_link(link)
                    doc.saveIncr()
                result = compare(self.original, self.download, self.audit)
                self.assertFalse(result["ok"])
                changed = result["pages"][0]["differences"]
                self.assertIn("links_sha256", changed)
                self.assertNotIn("pixels_sha256", changed)

    def test_pixel_text_and_page_changes(self):
        for change in ("pixels_sha256", "text_sha256", "size_px", "pages"):
            with self.subTest(change=change):
                self.download.write_bytes(self.original.read_bytes())
                with pymupdf.open(self.download) as doc:
                    if change == "pixels_sha256":
                        doc[1].draw_line((20, 20), (50, 50))
                    elif change == "text_sha256":
                        doc[1].insert_text((20, 20), "Invisible", render_mode=3)
                    elif change == "size_px":
                        doc[1].set_cropbox(pymupdf.Rect(0, 0, 190, 290))
                    else:
                        doc.new_page()
                    doc.saveIncr()
                result = compare(self.original, self.download, self.audit)
                self.assertFalse(result["ok"])
                if change == "pages":
                    self.assertIn("页数", result["errors"][0])
                else:
                    self.assertIn(change, result["pages"][1]["differences"])


if __name__ == "__main__":
    unittest.main()
