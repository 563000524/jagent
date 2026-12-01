"""读取 docx：段落 + 表格。由 python_run 工具调用。"""
import sys
from docx import Document

def main():
    if len(sys.argv) < 2:
        print("用法: script.py <docx路径>")
        return 1
    doc = Document(sys.argv[1])
    print("===== 段落 =====")
    for i, p in enumerate(doc.paragraphs):
        t = p.text.strip()
        if t:
            print(f"[{i}] {t}")
    print("\n===== 表格 =====")
    for ti, table in enumerate(doc.tables):
        print(f"--- 表 {ti + 1}（{len(table.rows)}行 × {len(table.columns)}列）---")
        for row in table.rows:
            cells = [c.text.strip().replace("\n", " ") for c in row.cells]
            print(" | ".join(cells))
    return 0

if __name__ == "__main__":
    sys.exit(main())
