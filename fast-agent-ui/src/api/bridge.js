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
function ensureStreamReader(sessionId, threadId) {
  if (readers.has(threadId)) return readers.get(threadId)
  const xhr = new XMLHttpRequest()
  const pos = streamPos.get(threadId) || 0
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
async function sendRun(groupId, sessionId, text, modelId) {
  const handle = await req('POST', '/api/chat/run', {
    sessionId: sessionId || '',
    text,
    groupId,
    modelId: modelId || ''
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
  createGroup: (name, description) =>
    req('POST', '/api/groups', { name, description }),
  /** purge=true 时把该分组的数据目录整个删掉 */
  deleteGroup: (id, purge = false) => req('POST', `/api/groups/${id}/delete?purge=${purge}`),
  /** 用文件管理器打开该分组的数据目录 */
  openGroupDir: (id) => req('POST', `/api/groups/${id}/open-dir`),
  /** 分组记录：MEMORY.md / AGENTS.md / memory/*.md */
  groupRecords: (id) => req('POST', `/api/groups/${id}/records`),

  // 会话（分组下）
  listSessions: (gid) => req('POST', `/api/groups/${gid}/sessions/list`),
  createSession: (gid) => req('POST', `/api/groups/${gid}/sessions`),
  deleteSession: (gid, sid) => req('POST', `/api/groups/${gid}/sessions/${sid}/delete`),
  getMessages: (gid, sid) => req('POST', `/api/groups/${gid}/sessions/${sid}/messages`),
  /** 记录该会话使用的模型，下次进入即恢复；传空表示回到默认模型 */
  setSessionModel: (gid, sid, modelId) =>
    req('POST', `/api/groups/${gid}/sessions/${sid}/model`, { modelId: modelId || '' }),
  // 对话（AgentScope 原生事件流：事件按 `agent:<TYPE>` 广播）
  sendRun,
  stopStream: (groupId, sessionId) => req('POST', '/api/chat/stop', { groupId, sessionId }),

  // 交付给用户的文件（模型调用 deliver_artifact 时落盘）
  /** 某会话交付过的文件，用于渲染下载卡片 */
  listFiles: (groupId, sessionId) =>
    req(
      'POST',
      `/api/files/list?groupId=${encodeURIComponent(groupId)}&sessionId=${encodeURIComponent(sessionId)}`
    ),
  /**
   * 另存为：后端弹系统保存框，用户选好路径后复制过去。
   * 返回 `{path, cancelled}`；取消时 path 是空串。
   *
   * WebView 没有下载能力，桌面态只能走这条路（见后端 FileController 注释）。
   */
  saveFileAs: (id) => req('POST', `/api/files/${encodeURIComponent(id)}/save-as`),
  /** 用系统默认程序打开 */
  openFile: (id) => req('POST', `/api/files/${encodeURIComponent(id)}/open`),
  /** 打开所在文件夹并选中 */
  revealFile: (id) => req('POST', `/api/files/${encodeURIComponent(id)}/reveal`),
  /** 取文件字节（预览用）：接口是 POST，不能再塞进 <img src> */
  fetchFile: async (id) =>
    (await reqRaw(`/api/files/${encodeURIComponent(id)}/raw`, {})).blob(),
  /**
   * 浏览器态下载：POST 取回 blob 再用临时链接触发保存。
   * 桌面壳的 WebKit 存不了文件，那条路走 saveFileAs。
   */
  downloadFile: async (id, name) => {
    const blob = await (await reqRaw(`/api/files/${encodeURIComponent(id)}/download`, {})).blob()
    const url = URL.createObjectURL(blob)
    const a = document.createElement('a')
    a.href = url
    a.download = name || ''
    document.body.appendChild(a)
    a.click()
    a.remove()
    setTimeout(() => URL.revokeObjectURL(url), 1000)
  },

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
  /** 调整优先级：数组顺序即优先级。只传 id 顺序，不碰其他字段 */
  reorderModels: (ids) => req('POST', '/api/models/reorder', ids)
}
