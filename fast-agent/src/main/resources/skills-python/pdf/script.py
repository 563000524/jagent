"""读取 PDF：元数据 + 指定页文字。由 python_run 工具调用。"""
import sys
from pypdf import PdfReader

def main():
    if len(sys.argv) < 2:
        print("用法: script.py <pdf路径> [页码|all]")
        return 1
    path = sys.argv[1]
    mode = sys.argv[2] if len(sys.argv) > 2 else ""
    reader = PdfReader(path)
    meta = reader.metadata or {}
    print(f"页数: {len(reader.pages)}")
    print(f"标题: {meta.get('/Title', '')}")
    print(f"作者: {meta.get('/Author', '')}")
    print("-" * 40)

    if mode == "all":
        pages = range(len(reader.pages))
    elif mode.isdigit():
        n = int(mode)
        pages = [n - 1] if 1 <= n <= len(reader.pages) else []
        if not pages:
            print(f"页码超出范围（1~{len(reader.pages)}）")
            return 1
    else:
        pages = range(min(3, len(reader.pages)))

    for i in pages:
        text = reader.pages[i].extract_text() or "（本页无可提取文字，可能是扫描图片）"
        print(f"\n===== 第 {i + 1} 页 =====")
        print(text)
    return 0

if __name__ == "__main__":
    sys.exit(main())
