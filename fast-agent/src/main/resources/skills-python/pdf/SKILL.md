---
name: jagent-pdf
description: 读取、摘要、检索本地 PDF。用户提到 PDF 文件并要求看内容、提取文字、找某段、统计页数时用本 skill。仅支持读取，不支持生成或编辑 PDF。
version: "1.0"
---

# PDF 阅读理解

用内置 Python 的 pypdf 提取内容。**必须用 `python_run` 工具**执行下面的脚本，不要用 shell 里的 python（用户机器未必装）。

## 用法

```
python_run(
  script = "<skill 目录>/script.py",
  args   = "<pdf绝对路径> [页码 或 all]",
  timeout_seconds = 120
)
```

脚本位置：`~/.jagent/.agentscope/skills/jagent-pdf/script.py`

- 不传页码：输出元数据（页数、标题、作者）+ 前 3 页文字
- 传数字：输出指定页（1-based）的全文
- 传 `all`：输出全部页文字（大文件会截断，建议按需取页）

## 注意

- pypdf 提取的是文本层；扫描件（图片 PDF）取不到文字，要如实说明，不要编造内容。
- 表格会被打散成文本，重要数字建议按页核对。
- 提取结果只作为依据，最终回答要给出页码出处。
