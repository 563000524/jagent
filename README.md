# JAgent（fast-agent）

面向企业办公场景的 Windows 桌面端 AI 助手。以对话为统一入口，依托大模型、工具调用与技能扩展，
完成公文写作、会议纪要整理、数据汇总分析与日常事务处理等任务。

应用采用免安装的绿色目录形态分发，内含独立 JRE，双击 `FastAgent.exe` 即可运行；
服务端仅监听本机回环地址，模型配置、会话与记忆数据全部留存于本地。

![Java](https://img.shields.io/badge/Java-21-orange)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.3.6-brightgreen)
![Vue](https://img.shields.io/badge/Vue-3.5-42b883)
![JavaFX](https://img.shields.io/badge/JavaFX-21.0.5-blueviolet)
![AgentScope](https://img.shields.io/badge/AgentScope%20Java-2.0.4-blue)
![Platform](https://img.shields.io/badge/platform-Windows-lightgrey)
![License](https://img.shields.io/badge/license-Apache--2.0-blue)

![JAgent 界面](docs/p1.png)

---

## 功能特性

| 特性 | 说明 |
| --- | --- |
| 桌面客户端 | 基于 JavaFX 原生窗口承载界面，经 jpackage 打包为含内嵌 JRE 的免安装目录 |
| 流式对话 | run 立即返回 threadId，事件落盘后用 SSE 按 pos 从任意位置续读；回复实时增量呈现、可重复读，模型思考过程单独展示 |
| 工具调用 | 内置文件读写、命令执行、脚本、记忆、子智能体等工具，支持逐项启停 |
| 技能扩展 | 以 `SKILL.md` 定义可插拔能力包，由模型依据 `description` 判断是否加载 |
| MCP 集成 | 支持配置 MCP 服务器，接入外部系统能力 |
| 分组 | **新建分组 = 选一个项目目录**，agent 在该目录里干活，不往其中写内部文件；会话索引与事件流在 `~/.jagent/<userId>/group/<groupId>/`，产出文件在 `~/.jagent/<userId>/downloads/<threadId>/`，记忆与状态在 `~/.jagent/.agentscope/<userId>/` |
| 记忆 | 上下文 = 长期记忆（`MEMORY.md`，框架每轮现读注入）+ 上 N 轮对话 + 当前问题；记忆改动下一轮即生效 |
| 模型无关 | 遵循 OpenAI 兼容协议，可对接 DeepSeek、硅基流动、OpenAI 及本地 Ollama 等服务 |
| 文件管理 | 每轮生成/改动过的文件以 `CUSTOM(file)` 事件写进该轮记录，界面直接显示在回答下方；支持预览与右键另存为 |
| 多用户隔离 | 模型配置、密钥、记忆与技能按登录用户分目录存储 |

## 技术栈

| 层次 | 技术选型 | 说明 |
| --- | --- | --- |
| 应用外壳 | JavaFX 21.0.5 | 提供原生窗口与 WebView 控件 |
| 界面 | Vue 3.5 + Vite 6 | 构建产物编译进后端 jar 的 `static/` 目录，随应用一并分发 |
| 智能体框架 | AgentScope Java 2.0.4 | 基于 `agentscope-harness`，提供工作空间、会话持久化、长期记忆与上下文压缩 |
| 服务端 | Spring Boot 3.3.6 / Java 21 | 内嵌 Tomcat，仅监听 `127.0.0.1`；桌面入口随机端口，无窗口入口固定 18080 |
| 通信协议 | 全 POST 接口 + SSE | `POST /api/chat/run` 返回 sessionId/threadId，`POST /api/chat/stream?threadId&pos` 从指定位置推原生事件 |
| 分发打包 | jpackage（JDK 21 内置） | 以 `app-image` 形式产出自带 JRE 的绿色目录 |

## 系统架构

应用为单进程双线程组结构：JavaFX 持有 UI 线程并渲染窗口，Spring Boot 在内嵌 Tomcat 上提供接口服务，
窗口内容区通过 WebView 控件呈现 Vue 页面。

开发调试时后端有两个入口：`com.fastagent.Launcher` 开 JavaFX 窗口（端口随机），
`com.fastagent.HeadlessLauncher` 只起后端不开窗口（默认 18080，配合 `npm run dev` 的代理）。

```
┌───────────────────────── FastAgent.exe（单进程） ─────────────────────────┐
│                                                                          │
│  ┌─ JavaFX 应用线程 ──────────────────────────────────────────────┐     │
│  │  Stage「JAgent」（原生窗口，可拖动 / 最小化 / 关闭）            │     │
│  │    └─ Scene                                                    │     │
│  │         └─ WebView 控件（内嵌 WebKit）                          │     │
│  │              └─ Vue 3 页面：会话侧栏 │ 消息区 │ 文件区 │ 配置中心 │     │
│  └──────────────────────────┬─────────────────────────────────────┘     │
│                             │ HTTP + SSE（127.0.0.1:随机端口，仅本机）   │
│  ┌──────────────────────────┴─────────────────────────────────────┐     │
│  │  Spring Boot 应用层                                             │     │
│  │   鉴权 │ 工作空间 │ 会话 │ 上下文装配 │ 模型网关 │ 文件与交付物   │     │
│  └──────────────────────────┬─────────────────────────────────────┘     │
│                             │                                            │
│  ┌───────────┬──────────────┴─────────┬──────────────┬─────────────┐   │
│  │ AgentScope│  本地存储 (JSON)        │ 技能 / 工具   │ MCP 客户端   │   │
│  └───────────┴────────────────────────┴──────────────┴─────────────┘   │
└──────────────────────────────────────────────────────────────────────────┘
                              │ HTTPS（OpenAI 兼容协议）
                     ┌────────┴────────┐
                     │  大模型服务 API  │
                     └─────────────────┘
```

## 目录结构

```
015-fast-agent/
├── fast-agent/                  后端工程（Spring Boot + JavaFX 外壳）
│   ├── src/main/java/com/fastagent/
│   │   ├── Launcher.java        桌面入口（JavaFX 窗口）
│   │   ├── HeadlessLauncher.java 无窗口入口（VSCode 启前端时用）
│   │   ├── entity/              数据对象，按 agent/config/file/group/model 分域
│   │   ├── service/
│   │   │   ├── biz/             原子能力（文件读写），按业务域分子包
│   │   │   │   ├── auth/        AuthService（登录）
│   │   │   │   ├── config/      ConfigService（config.yaml）
│   │   │   │   ├── model/       ModelsService（models.json）
│   │   │   │   ├── group/       GroupService（group.json）/ SessionService（sessions.json）
│   │   │   │   └── chat/        ThreadStreamStore（消息流 JSONL）
│   │   │   ├── bus/             业务领域操作，同样按业务域分子包
│   │   │   │   ├── chat/        ChatService（对话编排）
│   │   │   │   ├── agent/       AgentService / AgentRunner / TranscriptProjectionService
│   │   │   │   └── artifact/    ArtifactService（产出文件落盘 + CUSTOM(file) 事件）
│   │   │   ├── external/        拓展服务（tool/ 放自定义 AgentScope 工具，如 deliver_file）
│   │   │   └── <域>/req|resp/   各业务域自己的请求 / 响应对象
│   │   ├── config/              配置与拦截器（auth/ 子包放鉴权装配）
│   │   ├── web/                 REST 接口，按领域分包；各域下 req/ resp/ 放请求与响应对象
│   │   ├── jfx/                 JavaFX 窗口与对话框（外壳，不参与业务）
│   │   └── util/                AppLog（文件日志）、AppPaths（程序/数据目录）、UserPaths（按用户的数据路径）、AuthSupport 等
│   ├── src/main/resources/      application.yml 与前端构建产物 static/
│   └── dist/                    jpackage 产物（打包后生成）
├── fast-agent-ui/               前端工程（Vue 3 + Vite 6）
│   └── src/{views,components,api,utils}/
└── docs/                        界面截图
```

## 快速开始

### 环境要求

| 依赖 | 版本 | 说明 |
| --- | --- | --- |
| JDK | 21 及以上 | 工程使用 record、switch 表达式与虚拟线程 |
| Node.js | 18 及以上 | 用于构建前端 |
| Maven | 3.9 及以上 | 用于构建后端 |

### 开发运行

前后端分别以独立进程启动：

```powershell
# 后端：固定端口 18080（前端开发服务器已将 /api 代理至此）
mvn -f fast-agent\pom.xml spring-boot:run "-Dspring-boot.run.arguments=--server.port=18080"

# 前端：开发服务器，支持热更新
cd fast-agent-ui
npm install
npm run dev            # 访问 http://localhost:5173
```

浏览器打开 http://localhost:5173，使用默认账号登录。

首次使用时会自动进入「配置中心 → 模型配置」，添加模型并填写服务地址与 API Key 后即可开始对话。

### 构建与打包

构建按 **前端 → 后端 → jpackage** 三步执行，顺序不可调换：

```powershell
# 1. 构建前端，产物输出至后端 static/ 目录（vite outDir 已指向该位置）
cd fast-agent-ui
npm install
npm run build

# 2. 构建后端 jar
mvn -f fast-agent\pom.xml clean package

# 3. 生成含内嵌 JRE 的免安装目录（app-image 形式无需 WiX）
jpackage --type app-image --name FastAgent `
  --input fast-agent\target\app\lib --main-jar fast-agent-0.1.0.jar `
  --main-class com.fastagent.Launcher `
  --add-modules java.se,jdk.jsobject --java-options "-Dfile.encoding=UTF-8 -Xmx512m -XX:+UseSerialGC"
# 产物：FastAgent\FastAgent.exe
```

构建注意事项：

- `JAVA_HOME` 需显式指向 JDK 21，系统默认版本可能低于要求。
- `jdk.jsobject` 为 `javafx-web` 的必需模块（WebView 的 JS 桥），不可省略。
- 启动类 `Launcher` 需与 JavaFX `Application` 子类分离，符合 jpackage 启动器要求。
- `mvn package` 前应清空 `src/main/resources/static/`，避免历史哈希文件随构建产物一并打包。

## 数据存储

### 用户数据目录

模型配置与密钥按登录用户隔离存储，目录于用户登录成功时创建；记忆、技能、工具配置由 AgentScope 放在 `~/.jagent/.agentscope/<userId>/` 内自动管理。

```
~/.jagent/
├── <userId>/                       应用自己的数据（按用户）
│   ├── models.json      模型配置（含 API Key）
│   ├── config.yaml      系统提示词 / 温度 / 上下文条数 / 深度思考 / 默认模型
│   ├── group.json       分组登记表（每条的 projectPath 指向用户选的项目目录）
│   ├── group/<groupId>/
│   │   ├── sessions.json              该分组的会话索引
│   │   └── <sessionId>/               一次会话：flow.txt（对话流水）+ 各 threadId 事件流
│   ├── downloads/<threadId>/          agent 产出的文件（一次提问一个目录）
│   ├── projects/<groupId>/            没绑项目目录的分组的回落项目目录
│   └── logs/yyyyMMdd/   按用户、按天归档的日志 fast-agent.log
│
└── .agentscope/                     AgentScope 数据空间（与 <userId>/ 同级）
    └── <userId>/
        ├── MEMORY.md      长期记忆（所有分组共用，中间件每轮现读注入）
        ├── memory/<日期>.md
        ├── tools.json
        ├── skills/<名称>/SKILL.md
        ├── .state/        AgentState（会话历史）
        └── agents/…       transcript
```

用户选的项目目录里**不写任何内部文件**（`.jagent/` 已废弃，见下）。

数据根固定为当前用户主目录下的 `.jagent`，不随程序目录变更或版本升级迁移，界面也只展示这一处
路径（可打开）。用户标识在落盘前按白名单（`A-Za-z0-9_.-`）净化。

### 分组 = 一个项目目录

新建分组时选一个目录（界面弹系统「选择文件夹」），这个目录就是 agent 干活的地方：它的 cwd、
可写的项目根都指向这里。记忆、状态、技能全部由 AgentScope 管在 `~/.jagent/.agentscope/<userId>/`，
应用自己的数据（会话索引、每轮事件流）落 `~/.jagent/<userId>/group/<groupId>/` ——
**都不往用户项目里塞文件**，用户打开工程只会看到自己的东西。

同一个目录不能同时被两个分组绑定；默认分组没有项目目录，回落到
`~/.jagent/<userId>/projects/default/`。

删除分组默认仅移除登记；`purge=true` 时删该分组的 `group/<groupId>/` 与内置项目目录，
**用户自己选的项目目录一律不动**。

## 核心概念

| 概念 | 说明 |
| --- | --- |
| 分组（group） | **一个分组 = 一个项目目录**：新建时选目录，agent 在该目录里干活；后端一条 group 登记（含 `projectPath`），未指定时落 `default` |
| 数据空间 | AgentScope 概念：`~/.jagent/.agentscope/<userId>/`，存放记忆、状态与技能；界面上不直接暴露这个词 |
| 会话 | 分组内的一次对话，以 `sessionId` 隔离，正文由 AgentScope 持久化 |
| 模型配置 | 预设模型来自 `application.yml`（只读），自定义模型写 `models.json`，密钥仅存本地 |
| 上下文 | 每轮送给模型的是三段：**长期记忆**（`MEMORY.md`，框架每轮现读注入）+ **上 N 轮对话**（N = 配置里的上下文条数）+ **当前问题** |
| 技能 | 数据空间 `skills/<名称>/SKILL.md`，框架自动发现，无需应用注册 |
| 工具 | 工作空间 `tools.json`（白名单 + MCP），AgentScope 构建期自动读取 |
| 交付物 | 智能体产出文件单独落盘并生成卡片，支持预览、另存为与系统打开 |

界面右上「⋯ → 分组记录」可查看长期记忆、AGENTS.md 与每日记录（全部只读，由 AgentScope 维护）；配置中心只保留模型与通用设置。前端基于 Element Plus。

## 安全与隐私

- **本机运行**：服务仅监听 `127.0.0.1`，端口由系统随机分配，不对外网或局域网暴露。
- **密钥本地留存**：模型 API Key 仅写入本机用户数据目录，接口返回时做脱敏处理。
- **数据本地化**：会话、记忆与文件均落地本机磁盘，除模型服务调用外无其他外部通信。
- **鉴权实现说明**：当前版本账号为内置占位实现（见 `auth/AuthService.java`），令牌存于内存、
  进程重启即失效，适用于本机单用户场景；接入正式用户体系时替换该实现即可，对外接口保持不变。

## 后续规划

- 接入正式用户体系与持久化令牌
- 文档解析：支持 Word / PDF / Excel 内容提取并纳入上下文
- 企业知识库检索（本地向量索引）
- 扩充内置工具与技能模板
- macOS / Linux 平台打包支持

## 开源协议

本项目采用 [Apache License 2.0](LICENSE) 协议开源。
