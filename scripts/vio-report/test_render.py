"""Synthetic fixtures only. No device calls or retained images."""
from hashlib import sha256
import json
import os
from pathlib import Path
import tempfile
import unittest

import pymupdf

from PIL import Image
from playwright.sync_api import Error

from evidence import comparison, load_evidence
from render import javascript, markdown, render, verify_targets
from ui_map import candidates


class Booklet(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.dir = Path(tmp.name)
        self.src = self.dir / "draft.md"
        self.pdf = self.dir / "draft.pdf"
        self.proof = self.dir / "proof"
        self.manifest = self.dir / "captures.json"

    def pair(self):
        # Solid pixels exercise the data contract only. No booklet is distributed.
        def fixture(key, color):
            path = self.dir / (key + ".png")
            Image.new("RGB", (32, 64), color).save(path)
            return dict(file=path.name, commit=key*40, sha256=sha256(path.read_bytes()).hexdigest())
        return dict(before=fixture("a", "red"), after=fixture("b", "blue"),
                    checked=True, kind="emulator", title="合成单测", device="合成",
                    fixture="测试像素", route="路径", change="颜色", extra="无", counterexample="无")

    def test_invalid_or_bare_source(self):
        for case in ("流程图flowchart LR初稿", "flowchart LR\n A --> B", "```text\ngraph TD\nA-->B\n```",
                     "```mermaid\nflowchart TD\n A --> B", "![图](https://example.com/image.png)"):
            with self.subTest(case=case), self.assertRaises(ValueError):
                markdown("# 图\n\n" + case)

    def test_final_needs_every_capture(self):
        self.manifest.write_text(json.dumps({"planned": ["a", "b"], "captures": {"a": self.pair()}}))
        pages, status = load_evidence(self.manifest, False)
        self.assertEqual(len(pages), 1)
        self.assertEqual(status["missing"], ["b"])
        for path in (None, self.manifest):
            with self.assertRaises(ValueError):
                load_evidence(path, True)

    def test_bad_capture_pairs(self):
        pair = self.pair()
        for change in (dict(checked=False), dict(kind="mockup"), dict(device=""),
                       dict(after={**pair["after"], "sha256": "0"*64}),
                       dict(after={**pair["before"], "commit": "b"*40}),
                       dict(after={**pair["after"], "commit": "a"*40}),
                       dict(after={**pair["after"], "file": "../other.png"})):
            with self.subTest(change=change), self.assertRaises(ValueError):
                comparison(self.dir, {**pair, **change})

    def test_new_encoding_of_same_pixels_and_different_dimensions(self):
        pair = self.pair()
        image = self.dir / pair["after"]["file"]
        for size, color in (((32, 64), "red"), ((32, 68), "blue")):
            Image.new("RGB", size, color).save(image, compress_level=0)
            pair["after"]["sha256"] = sha256(image.read_bytes()).hexdigest()
            self.assertNotEqual(pair["before"]["sha256"], pair["after"]["sha256"])
            with self.assertRaisesRegex(ValueError, "相同屏幕尺寸"):
                comparison(self.dir, pair)

    def test_archive_and_pdf_are_separate(self):
        with self.assertRaisesRegex(ValueError, "独立路径"):
            render(self.src, self.pdf, self.pdf)

    def test_split_title_and_printed_destinations(self):
        with self.assertRaisesRegex(ValueError, "多行一级标题"):
            markdown("# 第一行" + chr(92) + "\n第二行")
        body, _ = markdown("第一行" + chr(92) + "\n第二行\n===")
        self.assertIn("<br", body[0])
        named = {"kind": pymupdf.LINK_NAMED, "page": 1}
        direct = {"kind": pymupdf.LINK_GOTO, "page": 0}
        verify_targets([named, direct], [1, 2], 2, 1)
        for links in ([named], [direct], [{**named, "page": -1}, direct]):
            with self.assertRaisesRegex(ValueError, "目录"):
                verify_targets(links, [1, 2], 2, 1)

    def test_pinned_bundle(self):
        self.src.write_bytes(b"wrong")
        with self.assertRaises(ValueError):
            javascript(self.src)

    def test_index_lines_not_verdicts(self):
        self.assertEqual(candidates("// LazyColumn()\nLazyColumn()\nitems.take(6)\n"),
                         ["2", "", "3", "", "", ""])

    def test_overflow_and_dead_links_do_not_replace_previous_copy(self):
        self.pdf.write_bytes(b"last known good")
        for body, message in (("很长" * 800, "越界"), ("[转到详情](#p2)", "无效链接")):
            self.src.write_text("# 示例\n\n"+body)
            with self.assertRaisesRegex(Error, message):
                render(self.src, self.pdf, self.proof)
            self.assertEqual(self.pdf.read_bytes(), b"last known good")
            self.assertFalse(self.proof.exists())

    def test_vectors_and_paired_layout(self):
        archive = Path(os.environ["MERMAID_TGZ"])
        self.src.write_text("""# 手机怎么验收

```mermaid
flowchart LR
 A[点进书房] --> B[输入书名] --> C[打开原书]
```

[翻页](#p2)

---

# 失败怎么找

```mermaid
flowchart TD
 A[看记录] --> B{有错误吗}
 B -->|有| C[查看原因]
 B -->|没有| D[完成]
```
""")
        self.manifest.write_text(json.dumps({"planned": ["pair"], "captures": {"pair": self.pair()}}))
        result = render(self.src, self.pdf, self.proof, archive, self.manifest, True)
        self.assertEqual([p["nodes"] for p in result["proofs"]], [3, 4])
        self.assertEqual([p["edges"] for p in result["proofs"]], [2, 3])
        self.assertEqual(len(list(self.proof.glob("page-*.png"))), 3)
        self.assertEqual(len(list(self.proof.glob("diagram-*.svg"))), 2)
        self.assertEqual(result["pages"][0]["links"], 2)
        self.assertTrue(result["final"])

    def test_broken_diagram_is_an_error(self):
        self.src.write_text("# 示例\n\n```mermaid\nflowchart LR\n A --> [\n```")
        with self.assertRaises(Error):
            render(self.src, self.pdf, self.proof, Path(os.environ["MERMAID_TGZ"]))
        self.assertFalse(self.pdf.exists())


if __name__ == "__main__":
    unittest.main()
