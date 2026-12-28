"""Attach only explicitly supplied, attested, paired Android screen captures."""
import base64
from dataclasses import dataclass
from hashlib import sha256
from html import escape
from io import BytesIO
import json
from pathlib import Path
import re

from PIL import Image, ImageOps


def required(item, key):
    value = item.get(key)
    if not isinstance(value, str) or not value.strip():
        raise ValueError(f"缺少取证说明 {key}")
    return escape(value.strip())


def read_capture(root, item):
    if set(item) != {"file", "commit", "sha256"}:
        raise ValueError("原图只能声明文件、提交号和摘要，前后顺序由清单决定")
    path = (root / item["file"]).resolve()
    if not path.is_relative_to(root) or path.suffix.lower() != ".png":
        raise ValueError("截图必须是取证目录内的 PNG")
    raw = path.read_bytes()
    if sha256(raw).hexdigest() != item["sha256"]:
        raise ValueError(f"截图摘要不符 {path.name}")
    if not valid_commit(item["commit"]):
        raise ValueError("请填写完整的构建提交号")
    with Image.open(BytesIO(raw), formats=["PNG"]) as image:
        image.load()
        ImageOps.exif_transpose(image, in_place=True)
        if image.width >= image.height or getattr(image, "is_animated", False):
            raise ValueError("此版式需要竖屏静态截图")
        visible = image.convert("RGBA")
        background = Image.new("RGBA", image.size, "white")
        background.alpha_composite(visible)
        pixels = sha256(background.tobytes()).hexdigest()
    encoded = base64.b64encode(raw).decode()
    return f'<img src="data:image/png;base64,{encoded}">', pixels, image.size


@dataclass(frozen=True)
class Frame:
    scene: str
    side: str
    page: int
    environment: tuple
    image: str
    pixels: str
    size: tuple
    commit: str


SIDES = {"before": "改前", "after": "改后"}


def valid_commit(value):
    return isinstance(value, str) and re.fullmatch(r"[0-9a-f]{40}", value) is not None


class CaptureIndex:
    """One first-hand declaration per decoded image, across the whole booklet."""
    def __init__(self, builds=None):
        if builds is not None and (
            not isinstance(builds, dict) or builds.keys() != SIDES.keys()
            or not all(valid_commit(value) for value in builds.values())
            or builds["before"] == builds["after"]
        ):
            raise ValueError("builds 需要不同的改前和改后完整提交号")
        self.builds = builds
        self.frames = {}
        self.originals = {}
        self.audit = {}

    def resolve(self, root, item, scene, page, side):
        raw = item[side]
        environment = tuple(item[key].strip() for key in ("kind", "device", "fixture", "route"))
        if not isinstance(raw, dict):
            raise ValueError("截图应为原图说明或复用说明")
        if "reuse" in raw:
            if set(raw) - {"reuse", "side"}:
                raise ValueError("复用截图不能同时另填文件、提交号或环境")
            source = raw["reuse"]
            if raw.get("side", side) != side:
                raise ValueError("复用不能颠倒改前和改后")
            if not isinstance(source, str) or source == scene:
                raise ValueError("复用须指向前面场景的原始截图")
            previous = self.originals.get((source, side))
            if not previous:
                raise ValueError("复用须指向前面场景的原始截图")
            if environment != previous.environment:
                raise ValueError("复用不能变更设备类型、设备、测试场景或操作路径")
            return previous
        image, pixels, size = read_capture(root, raw)
        frame = Frame(scene, side, page, environment, image, pixels, size, raw["commit"])
        previous = self.frames.get((pixels, size))
        if previous and previous.scene != scene:
            raise ValueError(f"重复截图已用于「{previous.scene}」{SIDES[previous.side]}，"
                             "请明确复用来源，不能另作设备证据")
        self.originals[(scene, side)] = frame
        self.frames[(pixels, size)] = frame
        return frame


def comparison(root, item, *, index=None, scene="单组", page=1):
    kinds = {"emulator": "模拟器", "test-device": "测试机"}
    if item.get("kind") not in kinds or item.get("checked") is not True:
        raise ValueError("取证人需确认同一测试机或模拟器、同一场景、已核对隐私")
    fields = {k: required(item, k) for k in (
        "title", "device", "fixture", "route", "change", "extra", "counterexample"
    )}
    if index is None:
        index = CaptureIndex()
    frames = {side: index.resolve(root, item, scene, page, side) for side in SIDES}
    left, right = frames.values()
    if left.size != right.size or left.pixels == right.pixels or left.commit == right.commit:
        raise ValueError("需相同屏幕尺寸、不同提交与不同画面")
    builds = {side: frame.commit for side, frame in frames.items()}
    if index.builds is None:
        index.builds = builds
    elif builds != index.builds:
        raise ValueError(f"「{scene}」的改前或改后提交与本册构建不一致")
    reused = [side for side, frame in frames.items() if frame.scene != scene]
    sources = {side: dict(scene=f.scene, side=f.side, page=f.page, commit=f.commit, pixels=f.pixels)
               for side, f in frames.items()}
    index.audit[scene] = dict(page=page, sources=sources, reused=reused)
    note = ""
    if reused:
        reason = required(item, "reuse_note")
        index.audit[scene]["reuse_note"] = item["reuse_note"]
        refs = "，".join(
            f'{SIDES[side]}引自<a href="#p{f.page}">第 {f.page} 页「{escape(f.scene)}」{SIDES[f.side]}</a>'
            for side, f in frames.items() if side in reused)
        note = f'<p class="device"><strong>复用原图</strong>　{refs}。{reason}</p>'
    # When neither frame is new, show the second observation with links, not another
    # copy of the same pictures that could be mistaken for a fresh device run.
    pictures = ""
    if len(reused) < 2:
        pictures = '<div class="pair">' + "".join(
            f'<div>{SIDES[side]} · {f.commit[:9]}{f.image}</div>' for side, f in frames.items()) + "</div>"
    return f"""
      <h1>{fields['title']}</h1>
      <p>{fields['route']}</p>
      {pictures}
      {note}
      <p class="device">{kinds[item['kind']]} · {fields['device']} · {fields['fixture']}</p>
      <p><strong>可见变化</strong>　{fields['change']}</p>
      <p><strong>再往前一步</strong>　{fields['extra']}</p>
      <p><strong>反例与局限</strong>　{fields['counterexample']}</p>"""


def unique_fields(pairs):
    out = {}
    for key, value in pairs:
        if key in out:
            raise ValueError(f"取证清单有重复字段 {key}")
        out[key] = value
    return out


def load_evidence(path: Path | None, final: bool, page_offset=0):
    if not path:
        if final:
            raise ValueError("定稿需要设备取证清单")
        return [], {}
    manifest = json.loads(path.read_text(encoding="utf-8"), object_pairs_hook=unique_fields)
    required_keys = manifest["planned"]
    if (not isinstance(required_keys, list) or not required_keys or
            not all(isinstance(k, str) and k.strip() for k in required_keys) or
            len(set(required_keys)) != len(required_keys)):
        raise ValueError("取证计划应列出不重复的场景")
    captures = manifest["captures"]
    if not isinstance(captures, dict) or set(captures) - set(required_keys):
        raise ValueError("有未列入计划的取证")
    missing = [k for k in required_keys if k not in captures]
    if final and missing:
        raise ValueError("缺少改前改后对照 " + "、".join(missing))
    pages = []
    if "builds" in manifest and manifest["builds"] is None:
        raise ValueError("builds 不能为 null")
    index = CaptureIndex(manifest.get("builds"))
    for scene in required_keys:
        if scene in captures:
            pages.append(comparison(path.resolve().parent, captures[scene], index=index, scene=scene,
                                    page=page_offset+len(pages)+1))
    return pages, {
        "builds": index.builds,
        "builds_declared": manifest.get("builds") is not None,
        "missing": missing,
        "distinct_frames": len(index.frames),
        "independent_pairs": sum(not entry["reused"] for entry in index.audit.values()),
        "provenance": index.audit,
        "verified_inputs": {
            k: {name: v[name] for name in ("kind", "device", "fixture", "before", "after")}
            for k, v in captures.items()
        }
    }
