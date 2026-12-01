---
name: jagent-docx
description: 读取本地 Word 文档（.docx）的段落与表格。用户提到 docx/Word 并要求看内容、摘要、找某段、提取表格时用本 skill。仅支持读取。
version: "1.0"
---

# Word 文档读取

用内置 Python 的 python-docx。**必须用 `python_run` 工具**执行脚本，不要用 shell 的 python。

## 用法

```
python_run(
  script = "~/.jagent/.agentscope/skills/jagent-docx/script.py",
  args   = "<docx绝对路径>",
  timeout_seconds = 120
)
```

输出：全部段落（带序号）+ 全部表格（行×列形式）。

## 注意

- 只支持 `.docx`；老 `.doc` 需用户先另存为 docx。
- 页眉页脚、批注、文本框内容 python-docx 取不到，不要据此断言"文档里没有"。
- 表格里的合并单元格可能被重复读取，关键数据建议对照原文。
