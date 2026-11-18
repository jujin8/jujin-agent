#!/usr/bin/env python3
"""轻量格式门：行尾空白、EOF 换行、Java 制表符。

不引入 spotless/checkstyle 的全仓重排 —— 那会产生一次无法 review 的巨型 diff。
这里只挡住**机械噪声**：
  - 代码/配置文件的尾随空格；
  - 文件末尾缺换行（diff 会显示 \\ No newline at end of file）；
  - Java 里的 tab（与空格混排）。
Markdown 不检查尾随空格（行尾两个空格是硬换行语法）。
"""
import subprocess
import sys
from pathlib import Path

TEXT_EXTS = ('.java', '.xml', '.yml', '.yaml', '.sh', '.py', '.ts', '.vue',
             '.json', '.mjs', '.css', '.properties')
# Markdown 只查 EOF 换行，不查尾随空格
MD_EXTS = ('.md',)


def tracked_files():
    out = subprocess.check_output(['git', 'ls-files']).decode('utf-8').splitlines()
    return [f for f in out if f.endswith(TEXT_EXTS + MD_EXTS)]


def main() -> int:
    problems = []
    for name in tracked_files():
        path = Path(name)
        try:
            raw = path.read_bytes()
        except OSError:
            continue
        if b'\x00' in raw:
            continue
        is_md = name.endswith(MD_EXTS)
        if raw and not raw.endswith(b'\n'):
            problems.append(f'{name}: 文件末尾缺少换行')
        for line_no, line in enumerate(raw.split(b'\n'), 1):
            if not is_md and line.rstrip(b' \t') != line:
                problems.append(f'{name}:{line_no}: 行尾空白')
            if name.endswith('.java') and b'\t' in line:
                problems.append(f'{name}:{line_no}: Java 文件含制表符')

    if problems:
        print(f'❌ 格式门失败（{len(problems)} 处）：')
        for p in problems[:40]:
            print('   ' + p)
        if len(problems) > 40:
            print(f'   … 另有 {len(problems) - 40} 处')
        return 1
    print('✅ 格式门通过（行尾空白 / EOF 换行 / Java 制表符）')
    return 0


if __name__ == '__main__':
    sys.exit(main())
