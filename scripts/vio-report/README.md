# 手机入口巡检报告

把 Markdown 里的横向、纵向 Mermaid 流程图画成带可选中文字的矢量 PDF。输出包括独立 SVG、从成品 PDF 栅格化的每页 PNG 和 audit.json。默认页眉写「巡检稿 · 待核验」。脚本不调用 Android、Gradle 或在线模型，不修改应用、签名及数据。只处理受信任的本地报告和经过隐私核对的测试素材。

## 在独立环境准备依赖

已验证 Linux、Python 3.12、系统 Chromium、Noto Sans CJK SC 和 Poppler。系统需要有 `chromium`、`fc-match`、`pdffonts`、`pdftoppm`，并安装中文常规与粗体。以下示例在仓库根目录执行，工作目录放在仓库外。安装依赖和取 npm 归档需要网络，渲染时 Chromium 离线运行。

```sh
WORK="$(mktemp -d)"
python3 -m venv "$WORK/venv"
PY="$WORK/venv/bin/python"
"$PY" -m pip install -r scripts/vio-report/requirements.txt
npm pack mermaid@11.17.2 --ignore-scripts --pack-destination "$WORK"
export MERMAID_TGZ="$WORK/mermaid-11.17.2.tgz"
"$PY" -B -m unittest discover -v -s scripts/vio-report
```

## 准备正文和生成巡检稿

每页恰好一个一级标题。需手动换行时，标题第一行末加反斜杠，最后一行下方另起一行 `===`，标题前不要加井号。独立一行的 `---` 前后各空一行分页。页内链接用 `#p1` 等页号。仅使用短文本、段落、列表、引用、表格、HTTP(S) 链接和带 mermaid 标记的独立流程图围栏。不要手工贴 SVG、图片、图表代码或将大段数据当正文。流程图至少两个节点和一条连接，复杂图拆页。模板见 [sample.md](sample.md)。

```sh
"$PY" -B scripts/vio-report/render.py scripts/vio-report/sample.md "$WORK/draft.pdf" \
  --mermaid-tgz "$MERMAID_TGZ" --proof-dir "$WORK/review-1"
"$PY" -B scripts/vio-report/ui_map.py HEAD "$WORK/ui-map.csv"
```

每轮换新的核验目录。脚本校验 Mermaid 官方包的 SHA-512，使用本地 `mermaid.render` 生成 SVG，检查节点、箭头、标签、页面边界和跳转，再以 CSS 页尺寸打印。成品用 Poppler 检查嵌入字体及 Unicode 映射，用 PyMuPDF 核对页数、中文正文与图签、矢量路径、命名及直接跳转目标和源码泄漏。最后按 120 dpi 从 PDF 渲染所有页。生成失败时不会用半成品替换上次成功的 PDF。仍须逐页放大检查缺字、错位、连线遮字、孤行、入口和结论，不可只看目录或 HTML 预览。

`ui_map.py` 在指定提交只读扫描 Android UI 目录的 Kotlin 文件，CSV 给出六类候选行号。空列不证明功能不存在，命中也不证明体验有问题。需继续核对实际手机入口、回调、记录归属和返回路径。动态插件、设备时序与桌面界面不在该静态检索的证明范围内。

## 手机前后对照

先由整合和取证人员列出计划场景。按相同测试机或模拟器、系统版本、分辨率、字号、语言、角色、合成数据及点击顺序取前后两张竖屏原始 PNG。保留原始测试记录和构建依据，不带私人聊天、账号、令牌或用户设备标识。只把可供审核的 PNG 放到取证清单相对目录，计算 `sha256sum`。示例中的尖括号必须换成真实材料。没有图的场景保留在 planned 中，不填入 captures。

```json
{
  "planned": ["书房搜索"],
  "builds": {"before": "<本册基线构建的 40 位提交号>", "after": "<本册候选构建的 40 位提交号>"},
  "captures": {
    "书房搜索": {
      "title": "按书名找到作品",
      "kind": "emulator",
      "device": "<设备型号、Android 版本和屏幕设置>",
      "fixture": "<合成场景>",
      "route": "<从底栏开始的点击顺序>",
      "change": "<两张图里可以观察的改变>",
      "extra": "<额外解决的细节>",
      "counterexample": "<反例与仍未验证的边界>",
      "checked": true,
      "before": {"file": "before.png", "commit": "<40 位提交号>", "sha256": "<64 位小写摘要>"},
      "after": {"file": "after.png", "commit": "<40 位提交号>", "sha256": "<64 位小写摘要>"}
    }
  }
}
```

kind 为 emulator 或 test-device。checked 表示取证人已人工核实环境一致、操作相同和隐私范围。渲染器会校验输入摘要、尺寸、可见像素是否相同、提交号格式和取证计划完整性。工具不能判断图片真实性、判断提交是否与安装包对应或代替独立审核。仅用时间变化、状态栏差异或不同滚动位置充数也应人工退回。自动测试的纯色像素只在临时目录测试排版与拒绝逻辑。Robolectric 主机绘图只能用于组件复核，不能作为这两类取证输入。

一本对照只比较同一基线和同一候选。取证前从两个安装包的实际构建记录填好 `builds`，改前都用 before，改后都用 after。不能把各工程不同提交的截图拼成一次集成包验收。多轮改版各生成一册。未声明 builds 的旧清单仍能用，脚本按 planned 顺序从首个有效对照确定全册版本，audit.json 中的 builds_declared 会为 false。此时首对的方向尤其要人工核对。

### 同一张截图用于多个观察点

整本以解码后的可见像素和尺寸识别每张图。直接重复声明会拒绝生成，改名、重新编码、交换前后图或更换提交号也一样。巡检稿与设备对照执行同样的去重检查。

合法复用时，在后一个场景保留完整的环境、点击路径和新观察说明，用下列字段替换对应的截图输入。只复用一张时，另一张仍按原格式填写。原始场景必须在 planned 中排在前面，kind、device、fixture 必须一致。引用只能直达原始输入，不能引用另一个引用或另填文件与提交号。side 省略时沿用当前的改前或改后位置。换环境需要重新拍摄。

```json
{
  "before": {"reuse": "书房搜索", "side": "before"},
  "after": {"reuse": "书房搜索", "side": "after"},
  "reuse_note": "同一页还可对照返回按钮的位置"
}
```

原场景的 route 也必须相同。显式写 side 只能同侧复用。PDF 会写明复用原因、原始场景、页码和前后位置，并提供跳转。两张图都复用时只附观察和链接，避免重复张贴。audit.json 的 provenance 可追到原图、构建和像素摘要，distinct_frames 为不同画面的数量，independent_pairs 仅统计两张都首次登记的场景。该检查限于同一本、同一份取证清单，不追踪另一本 PDF、裁切或局部改动，仍需人工核实真实设备与来源。

```sh
"$PY" -B scripts/vio-report/render.py "$WORK/report.md" "$WORK/comparison.pdf" \
  --mermaid-tgz "$MERMAID_TGZ" --proof-dir "$WORK/review-2" \
  --evidence "$WORK/captures.json" --final
```

缺图时去掉 `--final` 生成巡检稿，按计划顺序在正文后追加已有对照，缺项留在 audit.json 的 evidence.missing。定稿前核对正文和报告范围，删除已经失效的待验说明，在清单中列全这次真实改造范围。确认所有页面和可点击来源后再交付。

## 核验交付时下载的副本

保留原始生成稿、配套的 audit.json 和另存的下载稿。audit.json 的 `pdf_sha256` 只描述生成稿。浏览器打印前逐条登记链接和换行后每一块可点击区域，打印后用 PDF 实际的目标和四边坐标逐一配对，容许 Chromium 打印舍入的 0.4 点误差。audit.json 的 pages[].hotspots 记录排版预期与 pdf_rect。指向同页的两个按钮必须分别存在。

```sh
"$PY" -B scripts/vio-report/delivery.py "$WORK/comparison.pdf" "$WORK/download.pdf" \
  --audit "$WORK/review-2/audit.json" > "$WORK/receipt.json"
```

初次交付时按上述命令保存 receipt.json。已有独立核对过的同份下载稿摘要时，另加 `--delivered-sha256 "$DELIVERED_SHA256"`。不要拿生成稿摘要作为下载稿的期望值。脚本只读文件，校验生成稿与审计记录，分别记录两个完整文件的 SHA-256、长度与是否有名为 Content Credentials 的附件。逐页比较尺寸、同一渲染器下的 120 dpi 像素、提取文字及每个链接的点击区域和目标。核验未通过时返回非零。

来源凭证或其他元数据可令文件摘要不同。保留两个原件和两项摘要。页面与跳转相同只说明已检查项目一致，不能证明附件、其他元数据或凭证签发人可信。只靠文件前缀或追加长度也不能判断一致。重新生成 PDF 时，使用新一轮配套的 audit.json。

## 一手参考

- [Mermaid 渲染接口](https://mermaid.js.org/config/usage.html) 与 [上游 MIT 许可证](https://github.com/mermaid-js/mermaid/blob/develop/LICENSE)，使用本地 SVG 返回值，取消网络脚本及异步等待猜测。
- [Playwright PDF 接口](https://playwright.dev/docs/api/class-page#page-pdf) 与 [Apache 2.0 许可证](https://github.com/microsoft/playwright/blob/main/LICENSE)，采用打印媒体和 CSS 页尺寸。
- [Android 截图测试](https://developer.android.com/training/testing/ui-tests/screenshot) 与 [列表状态保存](https://developer.android.com/develop/ui/compose/state-saving)，用于控制可比条件和返回位置的复验。
- [PyMuPDF 许可](https://pymupdf.readthedocs.io/en/latest/about.html#license)，本地报告校验使用其 Python 包，未内嵌到 APK，也不随本工具分发依赖。
