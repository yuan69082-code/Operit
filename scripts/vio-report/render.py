#!/usr/bin/env python3
"""Render a local Markdown review booklet. Never print an unrendered diagram."""
import argparse
import base64
from collections import Counter
import hashlib
import json
from pathlib import Path
import re
import shutil
import subprocess
import tarfile
import tempfile

from markdown_it import MarkdownIt
from playwright.sync_api import sync_playwright
import pymupdf

from evidence import load_evidence

HERE = Path(__file__).resolve().parent
INTEGRITY = "V6K3C8EBdEsPFZXSKMJe6ppQOENxuHARr9GvHX4hh47lAbhMRD9qf4oEK7LoaRQxULMa80/qt5gHO73aCleBBg=="
FAMILY = "Noto Sans CJK SC"
FLOW = re.compile(r"(?<![a-z0-9_])(?:flowchart|graph)\s*(?:TD|TB|LR|BT|RL)(?![a-z0-9_])", re.I)
CJK = re.compile(r"[\u3400-\u9fff]")


def javascript(tgz):
    if not tgz:
        raise ValueError("含流程图时需要 --mermaid-tgz")
    digest = hashlib.sha512(tgz.read_bytes()).digest()
    if base64.b64encode(digest).decode() != INTEGRITY:
        raise ValueError("Mermaid 归档与 11.17.2 发布摘要不符")
    with tarfile.open(tgz) as archive:
        return archive.extractfile("package/dist/mermaid.min.js").read().decode()


def markdown(source):
    md = MarkdownIt("commonmark", {"html": False}).enable("table")
    groups, diagrams = [[]], []
    tokens = md.parse(source)
    lines = source.splitlines()
    for token in tokens:
        if token.type == "hr" and token.level == 0:
            groups.append([])
            continue
        if token.type in ("fence", "code_block"):
            if token.info.strip().lower() != "mermaid" or not FLOW.match(token.content.strip()):
                raise ValueError("只接受注明 mermaid 的流程图代码块")
            closing = lines[token.map[1] - 1].strip()
            if token.level or not closing.startswith(token.markup) or closing.strip(token.markup[0]):
                raise ValueError("流程图必须独立成段并闭合围栏")
            token.type = "html_block"
            diagrams.append(token.content.strip())
            token.content = f'<figure data-graph="{len(diagrams)-1}"></figure>'
        if token.type == "inline" and token.content.endswith("\\"):
            if groups[-1] and groups[-1][-1].tag == "h1":
                raise ValueError("多行一级标题请使用下划线式标题，避免单独印出反斜杠")
        if token.children and any(c.type == "image" for c in token.children):
            raise ValueError("设备截图请经 --evidence 加入")
        groups[-1].append(token)
    result = []
    for i, group in enumerate(groups, 1):
        if sum(t.tag == "h1" and t.nesting == 1 for t in group) != 1:
            raise ValueError(f"第 {i} 页需要恰好一个一级标题")
        body = md.renderer.render(group, md.options, {})
        if FLOW.search(body):
            raise ValueError(f"第 {i} 页流程图源码未进入渲染器")
        result.append(body)
    return result, diagrams


def document(pages, final):
    css = (HERE / "report.css").read_text(encoding="utf-8")
    label = "设备对照" if final else "巡检稿 · 待核验"
    html = f'<!doctype html><html lang="zh-CN"><meta charset="utf-8"><style>{css}</style><body>'
    for i, body in enumerate(pages, 1):
        html += f"""
        <section id="p{i}">
          <header><span>VIO LIFE　/　使用手册</span><span>{label}</span></header>
          <main>{body}</main>
          <footer><a href="#p1">回到首页</a><span>{i:02}　/　{len(pages):02}</span></footer>
        </section>"""
    return html + "</body></html>"


def print_chromium(pages, diagrams, tgz, final, pdf):
    executable = shutil.which("chromium")
    if not executable:
        raise ValueError("缺少 Chromium")
    font = subprocess.check_output(["fc-match", "-f", "%{family}", FAMILY], text=True)
    if FAMILY not in font:
        raise ValueError("请安装 Noto Sans CJK SC")
    script = javascript(tgz) if diagrams else None
    with sync_playwright() as api:
        browser = api.chromium.launch(executable_path=executable)
        context = browser.new_context(offline=True, service_workers="block")
        context.route("**/*", lambda route: route.abort())
        page = context.new_page()
        page.emulate_media(media="print")
        page.set_content(document(pages, final))
        if script:
            page.add_script_tag(content=script)
        result = page.evaluate((HERE / "diagrams.js").read_text(encoding="utf-8"),
                               {"sources": diagrams, "family": FAMILY})
        page.pdf(path=str(pdf), print_background=True, prefer_css_page_size=True, tagged=True)
        result["chromium"] = browser.version
        browser.close()
    return result


def verify_targets(links, expected, count, page_number, *, hotspots=None, bounds=None):
    # Chromium usually writes named destinations, not a direct GoTo action.
    targets = [link.get("page", -1) + 1 for link in links
               if link["kind"] in (pymupdf.LINK_GOTO, pymupdf.LINK_NAMED)]
    if Counter(expected) != Counter(targets) or any(not 1 <= page <= count for page in targets):
        raise ValueError(f"第 {page_number} 页的 PDF 目录与正文目标不一致")
    if hotspots is None:
        return
    pending = list(hotspots)
    if len(links) != len(pending):
        raise ValueError(f"第 {page_number} 页的链接区域数量不一致")
    for link in links:
        if link["kind"] in (pymupdf.LINK_GOTO, pymupdf.LINK_NAMED):
            target = link["page"] + 1
        elif link["kind"] == pymupdf.LINK_URI:
            target = link["uri"]
        else:
            raise ValueError(f"第 {page_number} 页有未声明的链接类型")
        rect = link["from"]
        if rect.is_empty or rect not in bounds:
            raise ValueError(f"第 {page_number} 页的链接区域为空或越界")
        # Chromium snaps each edge to CSS pixels before printing (0.375 pt
        # rounding, plus floating point error). Consume each fragment once.
        for n, wanted in enumerate(pending):
            if target == wanted["target"] and all(
                abs(a-b) <= 0.4 for a, b in zip(rect, wanted["rect"], strict=True)
            ):
                wanted["pdf_rect"] = list(rect)
                pending.pop(n)
                break
        else:
            raise ValueError(f"第 {page_number} 页的链接位置或目标不一致 {target}")


def verify_pdf(pdf, result):
    """Inspect the PDF itself, including Chinese glyph mapping and vector drawing paths."""
    # Chromium may embed CJK glyphs as Type 3 paths. Poppler identifies those
    # subsets even when extract_font has no standalone font program.
    fonts = subprocess.check_output(["pdffonts", str(pdf)], text=True).splitlines()[2:]
    if (not any("NotoSansCJK" in f for f in fonts)
            or any(f.split()[-5] != "yes" or f.split()[-3] != "yes" for f in fonts)):
        raise ValueError("缺少嵌入字体或 Unicode 映射")
    result["embedded_fonts"] = sorted({f.split()[0].split("+")[-1] for f in fonts})
    with pymupdf.open(pdf) as doc:
        if len(doc) != len(result["pages"]):
            raise ValueError("成品页数与版式不符")
        for i, page in enumerate(doc, 1):
            entry = result["pages"][i-1]
            content = page.get_text()
            if FLOW.search(content) or "\ufffd" in content or "\x00" in content:
                raise ValueError(f"第 {i} 页有未渲染源码或缺字")
            for expected in [entry.pop("text"), *entry["labels"]]:
                wanted = "".join(CJK.findall(expected))
                actual = "".join(CJK.findall(content))
                if wanted and wanted not in actual:
                    raise ValueError(f"第 {i} 页未检出完整中文 {wanted[:24]}")
            entry["paths"] = len(page.get_drawings())
            if entry["labels"] and (entry["paths"] < 3 or page.get_images()):
                raise ValueError(f"第 {i} 页未检出矢量图形")
            links = page.get_links()
            verify_targets(links, entry["destinations"], len(doc), i,
                           hotspots=entry["hotspots"], bounds=page.rect)
            entry["links"] = len(links)


def render(source, output, proof_dir, tgz=None, evidence=None, final=False):
    if output.suffix.lower() != ".pdf" or output.resolve() == source.resolve():
        raise ValueError("请选用单独的 PDF 输出文件")
    if proof_dir.resolve() == output.resolve() or proof_dir.resolve().is_relative_to(output.resolve()):
        raise ValueError("PDF 和核验目录需要独立路径")
    if proof_dir.exists():
        raise ValueError("请使用新的逐页核验目录，避免混入上轮旧图")
    raw = source.read_bytes()
    pages, diagrams = markdown(raw.decode("utf-8-sig"))
    comparisons, captures = load_evidence(evidence, final, page_offset=len(pages))
    output.parent.mkdir(parents=True, exist_ok=True)
    proof_dir.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=output.parent) as staging:
        pdf = Path(staging) / "book.pdf"
        result = print_chromium(pages + comparisons, diagrams, tgz, final, pdf)
        verify_pdf(pdf, result)
        result.update(source_sha256=hashlib.sha256(raw).hexdigest(),
                      pdf_sha256=hashlib.sha256(pdf.read_bytes()).hexdigest(),
                      evidence=captures, final=final)
        with tempfile.TemporaryDirectory(dir=proof_dir.parent) as temp:
            proof = Path(temp) / "proof"
            proof.mkdir()
            for i, diagram in enumerate(result["proofs"], 1):
                (proof / f"diagram-{i}.svg").write_text(diagram.pop("svg"), encoding="utf-8")
            subprocess.run(["pdftoppm", "-png", "-r", "120", str(pdf), str(proof/"page")], check=True)
            if len(list(proof.glob("page-*.png"))) != len(result["pages"]):
                raise ValueError("成品逐页栅格化不完整")
            (proof/"audit.json").write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")
            proof.rename(proof_dir)
        pdf.replace(output)
    return result


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--proof-dir", type=Path, required=True)
    parser.add_argument("--mermaid-tgz", type=Path)
    parser.add_argument("--evidence", type=Path)
    parser.add_argument("--final", action="store_true")
    args = parser.parse_args()
    report = render(args.source, args.output, args.proof_dir, args.mermaid_tgz, args.evidence, args.final)
    print(f"{len(report['pages'])} 页，{len(report['proofs'])} 张流程图，请逐页查看 {args.proof_dir}")
