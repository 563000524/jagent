/**
 * 桥接层：本机 HTTP 服务 + 按 pos 订阅的 SSE 消息流。所有请求自动带登录令牌。
 *
 * 对外只有 `api`（方法调用）与 `onEvent`（流式事件订阅）两个入口。
 */

const TOKEN_KEY = 'fastagent.token'
const JSON_HEADERS = { 'Content-Type': 'application/json' }

// ---------- 令牌 ----------

export function getToken() {
  try {
    return localStorage.getItem(TOKEN_KEY) || ''
  } catch {
    return ''
  }
}

export function setToken(token) {
  try {
    if (token) localStorage.setItem(TOKEN_KEY, token)
    else localStorage.removeItem(TOKEN_KEY)
  } catch {
    /* 隐私模式等场景忽略 */
  }
}

export function isLoggedIn() {
  return !!getToken()
}

/** 401 时广播，外层监听到就跳登录页 */
function broadcastUnauthorized() {
  window.dispatchEvent(new CustomEvent('fastagent:unauthorized'))
}

// ---------- 请求 ----------

/** multipart 上传：不设 Content-Type，让浏览器自动带 boundary；令牌仍要带 */
async function reqForm(method, path, form) {
  const headers = {}
  const token = getToken()
  if (token) headers['Authorization'] = 'Bearer ' + token
  const res = await fetch(path, { method, headers, body: form })
  const text = await res.text()
  if (res.status === 401) {
    setToken('')
    broadcastUnauthorized()
    throw new Error(extractMessage(text, '登录已过期，请重新登录'))
  }
  if (!res.ok) throw new Error(extractMessage(text, `HTTP ${res.status}`))
  return text ? JSON.parse(text) : null
}

async function req(method, path, body) {
  const headers = {}
  const token = getToken()
  if (token) headers['Authorization'] = 'Bearer ' + token
  if (body !== undefined) {
    Object.assign(headers, JSON_HEADERS)
  }
  const res = await fetch(path, {
    method,
    headers,
    body: body === undefined ? undefined : JSON.stringify(body)
  })
  const text = await res.text()
  if (res.status === 401) {
    setToken('')
    broadcastUnauthorized()
    throw new Error(extractMessage(text, '登录已过期，请重新登录'))
  }
  if (!res.ok) {
    throw new Error(extractMessage(text, `HTTP ${res.status}`))
  }
  return text ? JSON.parse(text) : null
}

/** 后端出错时返回 {"message": "..."}；解析不出来就退回原始文本 */
function extractMessage(text, fallback) {
  if (!text) return fallback
  try {
    const parsed = JSON.parse(text)
    return parsed.message || parsed.error || fallback
  } catch {
    return text.slice(0, 200) || fallback
  }
}

/** 取二进制 / 文本响应（文件预览、下载用；接口一律 POST） */
async function reqRaw(path, body) {
  const headers = { ...authHeader() }
  if (body !== undefined) headers['Content-Type'] = 'application/json'
  const res = await fetch(path, {
    method: 'POST',
    headers,
    body: body === undefined ? undefined : JSON.stringify(body)
  })
  if (res.status === 401) {
    setToken('')
    broadcastUnauthorized()
    throw new Error('登录已过期，请重新登录')
  }
  if (!res.ok) {
    throw new Error(extractMessage(await res.text(), `HTTP ${res.status}`))
  }
  return res
}

// ---------- 事件总线 ----------

const listeners = new Map()

/** 订阅流式事件，返回取消订阅函数 */
export function onEvent(name, handler) {
  if (!listeners.has(name)) listeners.set(name, new Set())
  listeners.get(name).add(handler)
  return () => listeners.get(name)?.delete(handler)
}

function emit(name, payload) {
  const set = listeners.get(name)
  if (!set) return
  set.forEach((fn) => {
    try {
      fn(payload)
    } catch (e) {
      logFrontend('error', `事件处理异常 ${name}: ${e?.message || e}`)
    }
  })
}

// ---------- 日志 ----------

export async function logFrontend(level, message) {
  const line = `[前端/${level}] ${message}`
  if (level === 'error') console.error(line)
  else if (level === 'warn') console.warn(line)
  else console.log(line)
  try {
    await fetch('/api/system/log', {
      method: 'POST',
      headers: { ...JSON_HEADERS, ...authHeader() },
      body: JSON.stringify({ level, message })
    })
  } catch {
    // 后端不可达时静默
  }
}

function authHeader() {
  const token = getToken()
  return token ? { Authorization: 'Bearer ' + token } : {}
}

// ---------- AgentScope 事件流（可重复读的文件流 + SSE） ----------

/** sessionId -> 当前这一次提问的 threadId（后端生成） */
const runThreadIds = new Map()
/** threadId -> 已读到的字节偏移（每帧事件自带，下次从这儿续读） */
const streamPos = new Map()
/** threadId -> 正在读的 XHR，避免同一 threadId 起两条重复消费 */
const readers = new Map()

/**
 * 从 pos 订阅 /api/chat/stream 的 SSE：后端先把文件里已有的事件追平，再跟随新事件。
 * 仍是异步 XHR 增量读 responseText（EventSource 不支持 POST body 与自定义头）。
 */
function ensureStreamReader(sessionId, threadId, fromTail = false) {
  if (readers.has(threadId)) return readers.get(threadId)
  const xhr = new XMLHttpRequest()
  // fromTail=true（确认恢复）：从文件当前末尾订阅，只推此后的新事件。
  // 不能从旧 pos 重读——否则会重放 REQUIRE_USER_CONFIRM，让用户把表单填两遍。
  const pos = fromTail ? -1 : (streamPos.get(threadId) || 0)
  xhr.open('POST',
    `/api/chat/stream?threadId=${encodeURIComponent(threadId)}&pos=${pos}`, true)
  const token = getToken()
  if (token) xhr.setRequestHeader('Authorization', 'Bearer ' + token)

  let offset = 0
  let buffer = ''
  let closed = false
  const close = () => {
    if (closed) return
    closed = true
    readers.delete(threadId)
  }
  const drain = () => {
    const chunk = xhr.responseText.substring(offset)
    offset = xhr.responseText.length
    buffer += chunk.replace(/\r/g, '')
    let idx
    while ((idx = buffer.indexOf('\n\n')) >= 0) {
      const frame = buffer.slice(0, idx)
      buffer = buffer.slice(idx + 2)
      let data = ''
      for (const line of frame.split('\n')) {
        if (line.startsWith('data:')) data += line.slice(5).trim()
      }
      if (!data) continue
      let payload
      try {
        payload = JSON.parse(data)
      } catch {
        continue
      }
      if (!payload?.type) continue
      if (typeof payload.pos === 'number') streamPos.set(threadId, payload.pos)
      emit('agent:' + payload.type, payload)
    }
  }

  xhr.onreadystatechange = () => {
    if (xhr.readyState === 3) {
      drain()
    } else if (xhr.readyState === 4) {
      drain()
      close()
      if (xhr.status === 401) {
        setToken('')
        broadcastUnauthorized()
      } else if (xhr.status !== 200) {
        emit('agent:CUSTOM', {
          type: 'CUSTOM', name: 'stream_error',
          value: { message: extractMessage(xhr.responseText, `HTTP ${xhr.status}`) },
          sessionId, threadId
        })
      }
    }
  }
  xhr.onerror = () => {
    close()
    emit('agent:CUSTOM', {
      type: 'CUSTOM', name: 'stream_error',
      value: { message: '无法连接本机服务，请查看日志' }, sessionId, threadId
    })
  }
  xhr.send()
  readers.set(threadId, xhr)
  return xhr
}

/**
 * 发起一轮对话（POST /api/chat/run）：只拿 sessionId / threadId，立即返回；
 * 推理在后台跑，事件由 /api/chat/stream 的 SSE 推回后按 agent:<type> 广播。
 *
 * @param {string} [modelId] 本轮使用的模型；不传则后端按「会话上次用的 → 默认模型」解析
 * @returns {Promise<string>} sessionId（新建会话时以后端返回的为准）
 */
async function sendRun(groupId, sessionId, text, modelId, attachments = []) {
  const handle = await req('POST', '/api/chat/run', {
    sessionId: sessionId || '',
    text,
    groupId,
    modelId: modelId || '',
    attachments
  })
  const realId = handle?.sessionId || sessionId
  const threadId = handle?.threadId
  if (!threadId) throw new Error('服务端没有返回 threadId')
  if (realId !== sessionId) runThreadIds.delete(sessionId)
  runThreadIds.set(realId, threadId)
  // 不 await：事件由 onEvent 持续推给界面，和原来的流式行为一致
  ensureStreamReader(realId, threadId)
  return realId
}

// ---------- 对外 API ----------
// 所有接口一律 POST；同一个 URL 要同时支持读和写时，写入走 /save 之类的子路径。

export const api = {
  // 登录
  login: (username, password, rememberMe = false) =>
    req('POST', '/api/auth/login', { username, password, rememberMe: !!rememberMe }),
  logout: () => req('POST', '/api/auth/logout'),
  me: () => req('POST', '/api/auth/me'),

  // 分组（group）
  listGroups: () => req('POST', '/api/groups/list'),
  /**
   * 新建分组：绑定一个项目目录。
   * @param {string} projectPath 目录绝对路径（由 pickDirectory 得到）
   * @param {string} [name] 显示名，留空取目录名
   */
  createGroup: (projectPath, name) =>
    req('POST', '/api/groups', { projectPath, name }),
  /** purge=true 时把该分组的数据目录整个删掉（不会删用户选的项目目录） */
  deleteGroup: (id, purge = false) => req('POST', `/api/groups/${id}/delete?purge=${purge}`),
  /** 用文件管理器打开该分组的项目目录 */
  openGroupDir: (id) => req('POST', `/api/groups/${id}/open-dir`),
  // 会话（分组下）
  listSessions: (gid) => req('POST', `/api/groups/${gid}/sessions/list`),
  createSession: (gid) => req('POST', `/api/groups/${gid}/sessions`),
  deleteSession: (gid, sid) => req('POST', `/api/groups/${gid}/sessions/${sid}/delete`),
  /**
   * 会话历史的一页（从最新往旧）：
   * `{ messages, hasMore, count, before }`。
   * @param {{before?: string, limit?: number}} [body] 不给 before = 最新 limit 轮
   */
  getMessages: (gid, sid, body) =>
    req('POST', `/api/groups/${gid}/sessions/${sid}/messages`, body || {}),
  /** 记录该会话使用的模型，下次进入即恢复；传空表示回到默认模型 */
  setSessionModel: (gid, sid, modelId) =>
    req('POST', `/api/groups/${gid}/sessions/${sid}/model`, { modelId: modelId || '' }),
  // 对话（AgentScope 原生事件流：事件按 `agent:<TYPE>` 广播）
  sendRun,
  stopStream: (groupId, sessionId) => req('POST', '/api/chat/stop', { groupId, sessionId }),

  // 文件动作：只认路径（事件流里的 CUSTOM(file) 事件带过来的绝对路径）
  /**
   * 另存为：后端弹系统保存框，用户选好路径后复制过去。
   * 返回 `{path, cancelled}`；取消时 path 是空串。
   *
   * WebView 没有下载能力，桌面态只有这一条路（见后端 FileController 注释）。
   */
  saveFileAs: (path) => req('POST', '/api/files/save-as', { path }),
  /** 用系统默认程序打开 */
  openFile: (path) => req('POST', '/api/files/open', { path }),
  /** 打开所在文件夹并选中 */
  revealFile: (path) => req('POST', '/api/files/reveal', { path }),
  /** 取文件字节（预览用）：接口是 POST，不能再塞进 <img src> */
  fetchFile: async (path) => (await reqRaw('/api/files/raw', { path })).blob(),

  // 系统
  openLogDir: async () => (await req('POST', '/api/system/open-log-dir')).dir,
  /**
   * 弹系统「选择文件夹」对话框，返回 `{dir, cancelled}`。
   * 非桌面模式（浏览器里调试前端）会抛错，那种情况下让用户手填路径。
   */
  pickDirectory: (initialDir) =>
    req('POST', '/api/system/pick-directory', { initialDir: initialDir || '' }),
  /** 打开某个配置目录；name 取值见后端 SystemController */
  openDir: (name) => req('POST', '/api/system/open-dir', { name }),

  // 通用设置（系统提示词 / 温度 / 上下文条数）
  getConfig: () => req('POST', '/api/config'),
  saveConfig: (cfg) => req('POST', '/api/config/save', cfg),

  // 工具开关：写 harness 认的 <数据空间>/<userId>/tools.json（只维护 deny 列表）
  listTools: () => req('POST', '/api/tools'),
  saveTools: (enabled, allNames) => req('POST', '/api/tools/save', { enabled, allNames }),

  // 附件上传：输入框 Ctrl+V / 拖拽的文件 → 存到用户数据根，返回绝对路径
  uploadAttachment: (file, sessionId) => {
    const fd = new FormData()
    fd.append('file', file)
    fd.append('sessionId', sessionId || '')
    return reqForm('POST', '/api/files/upload', fd)
  },

  // Skill 管理：列出、开关（目录改名）、查看详情
  listSkills: () => req('POST', '/api/skills/list'),
  toggleSkill: (id, enabled) => req('POST', '/api/skills/toggle', { id, enabled }),

  // 内置 Python 环境：初始化/启用后 python_run 工具可用（全路径执行，不注入 PATH）
  pythonStatus: () => req('POST', '/api/python/status'),
  pythonInit: () => req('POST', '/api/python/init'),
  pythonEnable: (enabled) => req('POST', '/api/python/enable', { enabled }),

  // 人机确认：pending 从 thread 事件流扫出来；决策后沿用原 threadId 恢复
  listInterrupts: (groupId, sessionId) =>
    req('POST', `/api/chat/interrupts?groupId=${encodeURIComponent(groupId)}&sessionId=${encodeURIComponent(sessionId)}`),
  sendConfirm: (body) => req('POST', '/api/chat/confirm', body),
  /** 确认后从上次的位置重订阅同一个 threadId（恢复事件追加在它后面） */
  resumeStreamReader: (sessionId, threadId) => ensureStreamReader(sessionId, threadId, true),

  // 模型配置：读写 .fastagent/models.json
  // 注意 id 走查询参数 —— 模型 id 里通常带斜杠（deepseek-ai/DeepSeek-V4-Flash），
  // 放进路径会被服务端拦掉
  listModels: () => req('POST', '/api/models/list'),
  /**
   * 新增或更新一条。
   *
   * @param {object} m 模型数据
   * @param {string} [originalId] 编辑时传「本条原本的 id」——模型名可改，
   *        改完必须仍是同一条记录，不传会变成新增一条
   */
  upsertModel: (m, originalId) =>
    req('POST', originalId ? `/api/models?originalId=${encodeURIComponent(originalId)}` : '/api/models', m),
  deleteModel: (id) => req('POST', `/api/models/delete?id=${encodeURIComponent(id)}`),
  activateModel: (id) => req('POST', `/api/models/activate?id=${encodeURIComponent(id)}`),
  /**
   * 查当前模型的账户余额。
   *
   * 服务商没这个接口（不是 OpenAI 规范）时后端会返回 `{ok:false, message}`，
   * 不是 HTTP 错误 —— 调用方按 ok 判断要不要显示。
   */
  modelBalance: (id) =>
    req('POST', `/api/models/balance${id ? `?id=${encodeURIComponent(id)}` : ''}`),
  /** 调整优先级：数组顺序即优先级。只传 id 顺序，不碰其他字段 */
  reorderModels: (ids) => req('POST', '/api/models/reorder', ids)
}
