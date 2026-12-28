"""Read-only map of source leads, not measurements of Android UI behavior."""
import argparse
import csv
from pathlib import Path
import re
import subprocess

UI = "app/src/main/java/com/ai/assistance/operit/ui/"
SIGNALS = {
    "纵向列表": r"\b(?:LazyColumn|LazyVerticalGrid|verticalScroll|VerticalPager)\s*\(",
    "开合候选": r"\b(?:expanded|isExpanded|AnimatedVisibility|expandVertically)\b|展开|收起",
    "截断候选": r"\btake(?:Last)?\(\s*\d+\s*\)|\bmaxLines\s*=\s*\d+",
    "滚动定位": r"\b(?:animateScrollTo(?:Item|Page)?|scrollTo(?:Item|Page)?|bringIntoView|stickyHeader)\s*[(\{]",
    "状态保存": r"\b(?:rememberSaveable|rememberLazyListState|rememberScrollState|SaveableStateProvider)\b",
    "弹窗候选": r"\b(?:\w*Dialog|ModalBottomSheet)\s*\(",
}


def candidates(text):
    lines = text.splitlines()
    return [" ".join(str(i) for i, line in enumerate(lines, 1)
                     if not line.strip().startswith(("import ", "//", "*")) and re.search(pattern, line))
            for pattern in SIGNALS.values()]


def build(repo, revision, dest):
    # Read a commit, so a later worktree edit cannot change the cited line numbers.
    def git(*args):
        return subprocess.check_output(["git", "-C", repo, *args])

    sha = git("rev-parse", "--verify", revision + "^{commit}").decode().strip()
    names = git("ls-tree", "-r", "--name-only", "-z", sha, "--", UI).decode().split("\0")
    paths = [name for name in names if name.endswith(".kt")]
    if not paths:
        raise ValueError("该提交中未找到 Android UI 目录")
    requests = "".join(f"{sha}:{path}\n" for path in paths).encode()
    rows = subprocess.check_output(["git", "-C", repo, "cat-file", "--batch"], input=requests)
    offset = 0
    with dest.open("x", encoding="utf-8-sig", newline="") as handle:
        output = csv.writer(handle)
        output.writerow(["基线", "区域", "路径", *SIGNALS])
        for path in paths:
            stop = rows.index(b"\n", offset)
            size = int(rows[offset:stop].split()[-1])
            offset = stop+1
            source = rows[offset:offset+size].decode()
            offset += size+1
            parts = path.removeprefix(UI).split("/")
            output.writerow([sha, parts[1] if parts[0] == "features" else parts[0],
                             path, *candidates(source)])
    print(f"{sha} · {len(paths)} 份 Kotlin 文件。数字为行号，须再查实际调用及手势。")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("revision")
    parser.add_argument("dest", type=Path)
    args = parser.parse_args()
    build(Path(__file__).resolve().parents[2], args.revision, args.dest)
