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
        for links in ([named], [named, named, named]):
            with self.assertRaisesRegex(ValueError, "目录"):
                verify_targets(links, [2, 2], 2, 1)

    def test_link_targets_and_positions_use_every_printed_fragment(self):
        # Include a wrapped anchor, two distinct references to page 1, and
        # an external link broken into fragments by inline formatting.
        self.src.write_text("# 回链\n\n[前](#p1)　[后](#p1)\n\n[" + "分行链接"*18 +
                            "](#p1)\n\n[带**粗体**的链接](https://example.org)")
        entry = render(self.src, self.pdf, self.proof)["pages"][0]
        areas = entry["hotspots"]
        self.assertGreater(sum(h["anchor"] == 2 for h in areas), 1)
        self.assertTrue(all("pdf_rect" in h for h in areas))
        with pymupdf.open(self.pdf) as doc:
            links, bounds = doc[0].get_links(), doc[0].rect
        def check(items):
            verify_targets(items, entry["destinations"], 1, 1, hotspots=areas, bounds=bounds)
        check(list(reversed(links)))
        uri = next(i for i, link in enumerate(links) if link["kind"] == pymupdf.LINK_URI)
        for index, replacement in (
            (0, None), (0, links[1]), (0, {**links[0], "from": pymupdf.Rect(-1, 2, 30, 40)}),
            (uri, None), (uri, {**links[uri], "uri": "https://example.org/different"}),
            (uri, {**links[uri], "from": links[0]["from"]})
        ):
            with self.subTest(index=index, replacement=replacement), self.assertRaises(ValueError):
                check(links[:index] + ([replacement] if replacement else []) + links[index+1:])

    def write_two(self, first, second):
        self.manifest.write_text(json.dumps({"planned": ["甲", "乙"],
                                             "captures": {"乙": second, "甲": first}}))

    def test_same_photos_cannot_be_another_run_or_environment(self):
        pair = self.pair()
        alias = self.dir / "alias.png"
        Image.new("RGBA", (32, 64), "red").save(alias, compress_level=0)
        copy = {**pair["before"], "file": alias.name, "sha256": sha256(alias.read_bytes()).hexdigest()}
        for changed in ({}, dict(kind="test-device"), dict(device="另一个模拟器"),
                        dict(before=pair["after"], after=pair["before"]),
                        dict(before=copy), dict(before={**copy, "commit":"c"*40})):
            self.write_two(pair, {**pair, **changed})
            for final in (False, True):
                with self.subTest(change=changed, final=final), self.assertRaisesRegex(ValueError, "重复截图"):
                    load_evidence(self.manifest, final)
        self.src.write_text("# 合成验收")
        self.pdf.write_bytes(b"previous")
        with self.assertRaisesRegex(ValueError, "重复截图"):
            render(self.src, self.pdf, self.proof, None, self.manifest, True)
        self.assertEqual(self.pdf.read_bytes(), b"previous")
        self.assertFalse(self.proof.exists())

    def test_reuse_requires_named_original_and_consistent_environment(self):
        pair = self.pair()
        reused = dict(pair, before={"reuse": "甲"}, after={"reuse": "甲"}, reuse_note="看另一个按钮")
        for change in (dict(kind="test-device"), dict(device="另一台"), dict(fixture="换数据"),
                       dict(route="另一个入口"),
                       dict(before={"reuse": "甲", "commit": "e"*40}),
                       dict(before={"reuse": "不存在"}), dict(before={"reuse": "乙"}),
                       dict(before={"reuse":"甲", "side":"after"}), dict(reuse_note=" ")):
            self.write_two(pair, {**reused, **change})
            with self.subTest(change=change), self.assertRaises(ValueError):
                load_evidence(self.manifest, True)
        self.manifest.write_text('{"planned":["a"],"planned":["b"],"captures":{}}')
        with self.assertRaisesRegex(ValueError, "重复字段"):
            load_evidence(self.manifest, False)

    def test_authorized_reuse_is_labeled_linked_and_not_counted_twice(self):
        pair = self.pair()
        reused = dict(pair, before={"reuse": "甲"}, after={"reuse": "甲"}, reuse_note="看另一个按钮")
        self.write_two(pair, reused)
        self.src.write_text("# 合成验收")
        result = render(self.src, self.pdf, self.proof, None, self.manifest, True)
        audit = result["evidence"]
        self.assertEqual((audit["distinct_frames"], audit["independent_pairs"]), (2, 1))
        self.assertEqual(audit["provenance"]["乙"]["sources"]["before"]["page"], 2)
        with pymupdf.open(self.pdf) as doc:
            self.assertIn("复用原图", doc[2].get_text())
            self.assertIn("看另一个按钮", doc[2].get_text())
            self.assertEqual(doc[2].get_image_info(), [])
            self.assertEqual([link["page"] for link in doc[2].get_links()], [1, 1, 0])

    def test_same_before_and_new_after(self):
        pair = self.pair()
        new = self.dir / "c.png"
        Image.new("RGB", (32, 64), "green").save(new)
        row = dict(file=new.name, commit="b"*40, sha256=sha256(new.read_bytes()).hexdigest())
        self.write_two(pair, dict(pair, before={"reuse": "甲"}, after=row, reuse_note="同一版本的后续操作"))
        pages, audit = load_evidence(self.manifest, True, page_offset=3)
        self.assertIn("#p4", pages[1])
        self.assertEqual(pages[1].count("<img "), 2)
        self.assertEqual((audit["distinct_frames"], audit["independent_pairs"]), (3, 1))
        self.assertEqual(audit["provenance"]["乙"]["reused"], ["before"])
        self.assertEqual(audit["builds"], {"before":"a"*40, "after":"b"*40})
        self.assertFalse(audit["builds_declared"])
        self.write_two(pair, dict(pair, before={"reuse":"甲"}, after=dict(row, commit="c"*40),
                                  reuse_note="混入另一候选"))
        with self.assertRaisesRegex(ValueError, "提交"):
            load_evidence(self.manifest, True)

    def test_reuse_cannot_reverse_both_sides_or_mix_commits(self):
        pair = self.pair()
        self.write_two(pair, dict(pair, before={"reuse":"甲", "side":"after"},
                                   after={"reuse":"甲", "side":"before"}, reuse_note="两面交换"))
        for final in (True, False):
            with self.assertRaisesRegex(ValueError, "颠倒"):
                load_evidence(self.manifest, final)
        other = dict(pair)
        for side, color in (("before", "green"), ("after", "black")):
            path = self.dir / f"second-{side}.png"
            Image.new("RGB", (32, 64), color).save(path)
            other[side] = dict(pair[side], file=path.name, sha256=sha256(path.read_bytes()).hexdigest())
        self.write_two(pair, other)
        self.assertEqual(load_evidence(self.manifest, True)[1]["independent_pairs"], 2)
        for side in ("before", "after"):
            self.write_two(pair, {**other, side:dict(other[side], commit="c"*40)})
            for final in (True, False):
                with self.assertRaisesRegex(ValueError, "提交"):
                    load_evidence(self.manifest, final)

    def test_declared_pair_pins_every_scene_including_the_first(self):
        pair = self.pair()
        good = dict(before="a"*40, after="b"*40)
        def read(builds):
            self.manifest.write_text(json.dumps(dict(planned=["甲"], builds=builds, captures={"甲":pair})))
            return load_evidence(self.manifest, True)[1]
        for bad in (None, {}, [], dict(before="a"*40), dict(good, before="b"*40),
                    dict(good, after="z"*40), dict(good, after="c"*40),
                    dict(before="b"*40, after="a"*40)):
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                read(bad)
        self.assertEqual(read(good)["builds"], good)
        self.assertTrue(read(good)["builds_declared"])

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
