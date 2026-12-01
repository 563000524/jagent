---
name: jagent-xlsx
description: 读取本地 Excel（xlsx/xlsm）与 CSV 的工作表、表头和数据。用户提到表格/Excel/统计/对账并要求看内容时用本 skill。仅支持读取，不做编辑。
version: "1.0"
---

# Excel 读取

用内置 Python 的 openpyxl。**必须用 `python_run` 工具**执行脚本，不要用 shell 的 python。

## 用法

```
python_run(
  script = "~/.jagent/.agentscope/skills/jagent-xlsx/script.py",
  args   = "<xlsx绝对路径> [sheet名] [最大行数]",
  timeout_seconds = 120
)
```

- 不传 sheet：列出所有 sheet 名与行列数
- 传 sheet 名：输出该表前 N 行（默认 50）

## 注意

- 只支持 `.xlsx/.xlsm`；老 `.xls` 需用户先另存为 xlsx。
- 公式单元格输出的是公式字符串（`=SUM(...)`），不是计算结果；需要结果时说明这一限制。
- 大表默认只取前 50 行，避免灌满上下文；需要更多时显式传行数。
