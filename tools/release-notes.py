"""Read the app version and its GitHub Release notes from the checkout."""

import argparse
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
APP_CONFIG = ROOT / "buildSrc/src/main/java/cn/stbu/config/AppConfig.java"


def app_version(tag):
    if tag:
        match = re.fullmatch(r"v?([0-9]+\.[0-9]+\.[0-9]+)", tag)
        if not match:
            raise SystemExit("Version tag 请填写 0.4.7 或 v0.4.7 这样的版本号，也可以留空。")
        return match.group(1)

    source = APP_CONFIG.read_text(encoding="utf-8")
    match = re.search(r'^\s*public static final String VERSION_NAME\s*=\s*"(\d+\.\d+\.\d+)"\s*;', source, re.M)
    if not match:
        raise SystemExit("AppConfig.java 中的 VERSION_NAME 应使用 0.4.7 这样的版本号。")
    return match.group(1)


def release_notes(version):
    changelog = (ROOT / "CHANGELOG.md").read_text(encoding="utf-8")
    sections = re.split(r"^##[ \t]+", changelog, flags=re.M)[1:]
    heading = re.compile(rf"{re.escape(version)}(?:\s+-\s+\d{{4}}-\d{{2}}-\d{{2}})?")
    matches = []
    for section in sections:
        title, _, body = section.partition("\n")
        if heading.fullmatch(title.strip()):
            matches.append(body.strip())
    if len(matches) != 1 or not matches[0]:
        raise SystemExit(f"请检查 CHANGELOG.md，确保「## {version}」仅出现一次且含有正文。")
    return matches[0]


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--version", action="store_true", help="只输出应用版本号")
    parser.add_argument("--tag", default="", help="本次构建使用的版本标签，留空读取 AppConfig.java")
    args = parser.parse_args()
    version = app_version(args.tag)
    print(version if args.version else release_notes(version))
