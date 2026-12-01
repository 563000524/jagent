"""读取 xlsx：列 sheet 或输出指定 sheet 的前 N 行。由 python_run 工具调用。"""
import sys
from openpyxl import load_workbook

def main():
    if len(sys.argv) < 2:
        print("用法: script.py <xlsx路径> [sheet名] [最大行数]")
        return 1
    path = sys.argv[1]
    wb = load_workbook(path, read_only=True, data_only=False)

    if len(sys.argv) < 3 or not sys.argv[2]:
        print("===== 工作表 =====")
        for ws in wb.worksheets:
            print(f"{ws.title}\t{ws.max_row}行 × {ws.max_column}列")
        return 0

    sheet = sys.argv[2]
    limit = int(sys.argv[3]) if len(sys.argv) > 3 and sys.argv[3].isdigit() else 50
    if sheet not in wb.sheetnames:
        print(f"sheet 不存在。可选: {', '.join(wb.sheetnames)}")
        return 1
    ws = wb[sheet]
    print(f"===== {sheet}（共 {ws.max_row} 行，显示前 {limit} 行）=====")
    for i, row in enumerate(ws.iter_rows(values_only=True)):
        if i >= limit:
            break
        cells = ["" if v is None else str(v).replace("\n", " ") for v in row]
        # 去掉行尾空列
        while cells and not cells[-1]:
            cells.pop()
        print(f"{i + 1}: " + " | ".join(cells))
    return 0

if __name__ == "__main__":
    sys.exit(main())
