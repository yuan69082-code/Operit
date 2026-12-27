"""Attach only explicitly supplied, attested, paired Android screen captures."""
import base64
from hashlib import sha256
from html import escape
from io import BytesIO
import json
from pathlib import Path
import re

from PIL import Image


def required(item, key):
    value = item.get(key)
    if not isinstance(value, str) or not value.strip():
        raise ValueError(f"缺少取证说明 {key}")
    return escape(value.strip())


def read_capture(root, item):
    path = (root / item["file"]).resolve()
    if not path.is_relative_to(root) or path.suffix.lower() != ".png":
        raise ValueError("截图必须是取证目录内的 PNG")
    raw = path.read_bytes()
    if sha256(raw).hexdigest() != item["sha256"]:
        raise ValueError(f"截图摘要不符 {path.name}")
    if not re.fullmatch(r"[0-9a-f]{40}", item["commit"]):
        raise ValueError("请填写完整的构建提交号")
    with Image.open(BytesIO(raw), formats=["PNG"]) as image:
        image.load()
        if image.width >= image.height or getattr(image, "is_animated", False):
            raise ValueError("此版式需要竖屏静态截图")
        visible = image.convert("RGBA")
        background = Image.new("RGBA", image.size, "white")
        background.alpha_composite(visible)
        pixels = sha256(background.tobytes()).hexdigest()
    encoded = base64.b64encode(raw).decode()
    return f'<img src="data:image/png;base64,{encoded}">', pixels, image.size


def comparison(root, item):
    kinds = {"emulator": "模拟器", "test-device": "测试机"}
    if item.get("kind") not in kinds or item.get("checked") is not True:
        raise ValueError("取证人需确认同一测试机或模拟器、同一场景、已核对隐私")
    before, after = item["before"], item["after"]
    left, first, size = read_capture(root, before)
    right, second, other = read_capture(root, after)
    if size != other or first == second or before["commit"] == after["commit"]:
        raise ValueError("需相同屏幕尺寸、不同提交与不同画面")
    fields = {k: required(item, k) for k in (
        "title", "device", "fixture", "route", "change", "extra", "counterexample"
    )}
    return f"""
      <h1>{fields['title']}</h1>
      <p>{fields['route']}</p>
      <div class="pair">
        <div>改前 · {before['commit'][:9]}{left}</div>
        <div>改后 · {after['commit'][:9]}{right}</div>
      </div>
      <p class="device">{kinds[item['kind']]} · {fields['device']} · {fields['fixture']}</p>
      <p><strong>可见变化</strong>　{fields['change']}</p>
      <p><strong>再往前一步</strong>　{fields['extra']}</p>
      <p><strong>反例与局限</strong>　{fields['counterexample']}</p>"""


def load_evidence(path: Path | None, final: bool):
    if not path:
        if final:
            raise ValueError("定稿需要设备取证清单")
        return [], {}
    manifest = json.loads(path.read_text(encoding="utf-8"))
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
    pages = [comparison(path.resolve().parent, captures[k]) for k in required_keys if k in captures]
    return pages, {"missing": missing, "verified_inputs": {
        k: {name: v[name] for name in ("kind", "device", "before", "after")} for k, v in captures.items()
    }}
