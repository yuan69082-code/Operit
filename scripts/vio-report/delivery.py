#!/usr/bin/env python3
"""Compare a generated booklet and a downloaded copy, without rewriting either PDF."""
import argparse
import hashlib
import json
from pathlib import Path

import pymupdf

DPI = 120


def digest(data):
    return hashlib.sha256(data).hexdigest()


def page_signature(page):
    # xref and /NM are PDF bookkeeping. Keep the hit area and the entire
    # destination together, including named targets, coordinates and zoom.
    links = []
    for link in page.get_links():
        action = {k: v for k, v in link.items() if k not in ("xref", "id")}
        links.append(json.dumps(action, default=list, sort_keys=True, allow_nan=False))
    # Annotation order may change. Do not use a set: two links to the same
    # target can be separate controls, and a missing control must be detected.
    links.sort()
    pixmap = page.get_pixmap(dpi=DPI, colorspace=pymupdf.csRGB, alpha=False, annots=True)
    return {
        "rect": list(page.rect),
        "size_px": [pixmap.width, pixmap.height],
        "pixels_sha256": digest(pixmap.samples_mv),
        "text_sha256": digest(page.get_text().encode("utf-8")),
        "links": len(links),
        "links_sha256": digest(json.dumps(links).encode("ascii")),
    }


def compare(generated, delivered, audit, delivered_sha256=None):
    # Hash and render the very same bytes. Platform provenance may arrive in
    # an incremental PDF update. Never remove it, even in the comparison copy.
    original, download = generated.read_bytes(), delivered.read_bytes()
    expected = json.loads(audit.read_text(encoding="utf-8"))["pdf_sha256"]
    result = {
        "ok": False,
        "generated": {"sha256": digest(original), "bytes": len(original)},
        "delivered": {"sha256": digest(download), "bytes": len(download)},
        "byte_identical": original == download,
        "delivered_sha256_checked": delivered_sha256 is not None,
        "appended_bytes": len(download) - len(original) if download.startswith(original) else None,
        "renderer": f"PyMuPDF {pymupdf.VersionBind}",
        "dpi": DPI,
        "pages": [],
        "errors": [],
        "scope": "只核对文件摘要和逐页显示、文字与链接，保留来源凭证。未验证 Content Credentials 的签发者或真实性。",
    }
    if result["generated"]["sha256"] != expected:
        result["errors"].append("生成稿 SHA-256 与原始 audit.json 不一致")
    if delivered_sha256 is not None and result["delivered"]["sha256"] != delivered_sha256.lower():
        result["errors"].append("交付稿 SHA-256 与指定的交付摘要不一致")
    if result["errors"]:
        return result

    with pymupdf.open(stream=original, filetype="pdf") as a, pymupdf.open(stream=download, filetype="pdf") as b:
        for name, doc in (("generated", a), ("delivered", b)):
            if not doc.is_pdf or doc.needs_pass or doc.is_repaired or not len(doc):
                raise ValueError(f"{name} 需要可直接打开的完整 PDF")
            result[name]["page_count"] = len(doc)
            result[name]["content_credentials_named_attachment"] = "Content Credentials" in doc.embfile_names()
        if len(a) != len(b):
            result["errors"].append("交付稿与生成稿页数不同")
            return result
        for number, (left, right) in enumerate(zip(a, b), 1):
            first, second = page_signature(left), page_signature(right)
            differences = [key for key in first if first[key] != second[key]]
            result["pages"].append({"page": number, "generated": first, "delivered": second,
                                    "differences": differences})
            if differences:
                result["errors"].append(f"第 {number} 页不同的项目有 " + "、".join(differences))

    result["ok"] = not result["errors"]
    if result["ok"]:
        match = "两份文件字节相同。" if result["byte_identical"] else "两份文件摘要不同，可能含不同的来源凭证或元数据。"
        result["summary"] = match + f"逐页尺寸、{DPI} dpi 像素、提取文字、链接数量及各自的位置和目标均一致。"
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("generated", type=Path)
    parser.add_argument("delivered", type=Path)
    parser.add_argument("--audit", type=Path, required=True)
    parser.add_argument("--delivered-sha256", help="上次核验同一份交付稿时记录的 SHA-256")
    args = parser.parse_args()
    try:
        result = compare(args.generated, args.delivered, args.audit, args.delivered_sha256)
    except (OSError, ValueError, KeyError, TypeError, RuntimeError) as error:
        result = {"ok": False, "errors": [str(error)]}
    print(json.dumps(result, ensure_ascii=False, indent=2))
    return 0 if result["ok"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
