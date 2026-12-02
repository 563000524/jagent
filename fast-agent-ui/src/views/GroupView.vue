<script setup>
import { computed, onMounted, onUnmounted, reactive, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { api, logFrontend, onEvent } from '../api/bridge'
import { friendlyError } from '../utils/friendlyError'
import ChatPanel from '../components/ChatPanel.vue'
import FilePreviewDrawer from '../components/FilePreviewDrawer.vue'
import ConfigCenter from '../components/ConfigCenter.vue'

const props = defineProps({
  /** 登录用户 { userId, username }，来自 App.vue 的 /api/auth/me */
  user: { type: Object, default: null },
  /** App 层的配置页开关：true 时右侧主区渲染配置页 */
  configOpen: { type: Boolean, default: false }
})

const emit = defineEmits(['logout', 'config', 'config-close'])

/** 左下角用户块显示的名字；没有用户名就用 id 兜底 */
const userName = computed(() => props.user?.username || props.user?.userId || '未登录')
/** 头像只放一个字（中文取首字，英文取首字母） */
const userInitial = computed(() => (userName.value || '?').slice(0, 1).toUpperCase())

/** 默认分组 id，与后端 AppConstants.DEFAULT_GROUP_ID 一致：新建任务未指定分组时落这里 */
const DEFAULT_GROUP_ID = 'default'

/**
 * 所有分组及其会话。名词约定：
 * - 分组（group）——界面概念，左侧树里的节点，点开是一组对话；后端对应一条 group 登记。
 * - AgentScope 数据空间——即 ~/.jagent/.agentscope/ 这个目录，框架自己管；
 *   记忆、技能、工具配置由框架放在这里，同一用户的所有分组共用，界面上不直接暴露这个词。
 * - 对话（session）——分组内的一次会话，对应 AgentScope 的 sessionId。
 *
 * <p>界面模仿 WorkBuddy：左侧「新建任务」+ 分组树，每个分组展开是该组的一组对话，
 * 点某条对话就在右侧看它的完整记录。后端保证每个用户都有 default 分组，
 * 承载未指定分组的会话。
 */
const groups = ref([]) // [{ id, name, ... , sessions: [...] }]
const expanded = reactive({}) // groupId -> 是否展开，默认全展开
/** groupId -> 是否展示超过 5 条的会话；默认折叠，点「查看更多」展开 */
const showAllSessions = reactive({})
const sessions = ref([]) // 当前分组的会话（保持既有逻辑：currentSession/modelFor 都读它）
const currentGroupId = ref(DEFAULT_GROUP_ID)
const currentId = ref('')

/**
 * 「现在」的时间戳，每 30 秒推一次 —— 侧栏的「x分钟前」靠它自己变旧。
 *
 * <p>直接调 Date.now() 不会让模板重算（不是响应式依赖），必须读一个 ref。
 */
const now = ref(Date.now())
let agoTimer = 0

/**
 * 会话的最后活动时间，渲染成「刚刚 / x分钟前 / x小时前 / x天前」。
 *
 * <p>优先用本轮结束时刻（{@code stream.finishedAt}，只在本次进程内有），
 * 否则回落到服务端的 {@code updatedAt} —— 那个其实是「最后一次提问」的时间，
 * 重启后再看会偏早，但顺序仍然对。
 */
function agoOf(s, st) {
  // 兼容三种序列化形态：数值时间戳 / ISO 字符串（Spring Boot 默认）/ 解析不出来
  const raw = s?.updatedAt
  const t = st?.finishedAt || (typeof raw === 'number' ? raw : Date.parse(raw || '')) || 0
  if (!t) return ''
  const diff = now.value - t
  if (diff < 60000) return '刚刚'
  const m = Math.floor(diff / 60000)
  if (m < 60) return `${m}分钟前`
  const h = Math.floor(m / 60)
  if (h < 24) return `${h}小时前`
  const d = Math.floor(h / 24)
  if (d < 30) return `${d}天前`
  return `${Math.floor(d / 30)}个月前`
}
const streams = reactive({}) // sessionId -> { content, reasoning, running, error, seq }
const stopping = ref(false)
/** 可选的模型列表（来自模型配置） */
const models = ref([])

/** 分组右键菜单：{ groupId, x, y } | null，坐标是视口坐标 */
const groupMenu = ref(null)
/** 右侧预览中的文件（来自卡片点击）；null = 收起 */
// 当前弹出的确认框：{ confirm, threadId, readonly }
const activeConfirm = ref(null)

/** 配置页是否有未保存改动（由 ConfigCenter 的子面板上报） */
const configDirty = ref(false)

/** 左上角「返回对话」：有未保存改动时先确认 */
async function backFromConfig() {
  if (configDirty.value) {
    try {
      await ElMessageBox.confirm('有未保存的改动，确定返回对话吗？', '关闭配置', {
        confirmButtonText: '放弃改动',
        cancelButtonText: '继续编辑',
        type: 'warning'
      })
    } catch {
      return
    }
  }
  configDirty.value = false
  emit('config-close')
}
/** 已提交过的 replyId：防止事件重放（如确认恢复时从旧 pos 重读）导致同一表单重复弹出 */
const handledConfirmIds = new Set()

const previewFile = ref(null)

/**
 * 待发送队列：`sessionId -> [{ id, text }]`。
 *
 * <p>生成中提交的消息排在这里，等**这一轮真的结束**再由 {@link pumpQueue} 依次发出。
 * 队列放在这一层而不是 ChatPanel：出队要跟着 run 的生命周期走，而 run 状态（streams）都在这里。
 *
 * <p>按会话存：切到别的会话不会把自己的队列弄丢，也不会串台。
 */
const queue = reactive({})

const currentQueue = computed(() => queue[currentId.value] || [])

/**
 * 最近一次「由队列自动发出」的消息：`{ sid, text, at }`。
 *
 * <p>给 ChatPanel 用 —— 正常发送是用户自己点的，那边会立刻补一条「我」的气泡；
 * 队列是外面自动发的，不打个招呼的话，这一轮生成期间看不到自己的问题
 * （消息要等落库后 load() 才回来）。
 */
const queueSent = ref(null)

/**
 * 队列暂停标记：`sessionId -> true`。
 *
 * <p>用户按「停止」时置上 —— 否则那一轮的 AGENT_END 一到，队列立刻自己往下发，
 * 界面上看起来就是「停止没生效」。暂停后队列原样留着，等用户点「继续发送」；
 * 也可以直接在输入框里发新消息（默认当作「继续」）。
 */
const paused = reactive({})

/**
 * 已收尾、正等「权威历史重载完成」再出队的会话。
 *
 * <p>见 {@link finishTurn}：出队不能和「本轮结束」挤在同一个 tick 里。
 * 是个瞬时标记（一次接口往返），重载完成即消费掉。
 */
const pendingPump = new Set()

let queueSeq = 0

function qid() {
  return 'q' + Date.now().toString(36) + (queueSeq++).toString(36)
}

let offs = []
/** 本组件是否已卸载：onMounted 里有 await，订阅要等 await 之后才注册，见 onMounted 末尾 */
let unmounted = false

const currentSession = computed(
  () => sessions.value.find((s) => s.sessionId === currentId.value) || null
)
/** 当前分组（顶栏显示名字与项目目录） */
const currentGroup = computed(() => groups.value.find((g) => g.id === currentGroupId.value) || null)
const currentStream = computed(() => streams[currentId.value] || null)

/**
 * 当前会话生效的模型。
 *
 * <p>优先用会话自己记录的那个（上次在这个会话里选的），没有就用默认模型 ——
 * 所以「新建会话」自动落到默认模型，「回到老会话」自动恢复它上次用的。
 * 会话记的模型被删掉时也回落默认，不会因为删配置把会话卡死。
 */
const currentModelId = computed(() => {
  const list = models.value
  if (!list.length) {
    return ''
  }
  const saved = currentSession.value?.modelId
  if (saved && list.some((m) => m.id === saved)) {
    return saved
  }
  return (list.find((m) => m.active) || list[0]).id
})

async function loadModels() {
  try {
    const r = await api.listModels()
    models.value = r.models || []
    loadBalance()
  } catch (e) {
    logFrontend('warn', `加载模型列表失败: ${e?.message || e}`)
  }
}

/**
 * 当前模型的账户余额。
 *
 * 只有 DeepSeek 这类提供 `/user/balance` 的服务商才有值，其他家后端会返回
 * `{ok:false}`，此时输入框旁边什么都不显示 —— 不拿「查不到余额」去打扰用户。
 */
const balance = ref(null)

async function loadBalance() {
  try {
    balance.value = await api.modelBalance(currentModelId.value || undefined)
  } catch (e) {
    balance.value = { ok: false, message: String(e?.message || e) }
  }
}

// 切会话会连带切换生效模型，余额要跟着刷新
watch(currentModelId, () => loadBalance())

/** 切换当前会话使用的模型，记到会话索引上，下次进入自动恢复 */
async function pickModel(id) {
  const sid = currentId.value
  if (!sid || !id) return
  try {
    const info = await api.setSessionModel(currentGroupId.value, sid, id)
    const s = sessions.value.find((x) => x.sessionId === sid)
    if (s) s.modelId = info.modelId
    notify('已切换模型，这个会话下次进入仍用它')
  } catch (e) {
    notify(String(e?.message || e))
  }
}

/** 轻提示：直接用 Element Plus 的消息条，不再自己画一个 toast */
function notify(msg) {
  ElMessage({ message: String(msg), duration: 2600, showClose: false })
}

/**
 * 在鼠标位置弹出分组菜单。
 *
 * <p>只做「打开项目目录」一件事，所以没用 el-dropdown（它只能挂在元素上、位置由 popper 决定，
 * 贴不到鼠标点）。菜单用 position: fixed 直接跟着 clientX/clientY 走，
 * 点外面或按 Esc 关掉。
 */
function openGroupMenu(g, e) {
  // 靠近底边时上翻，别把菜单顶出可视区
  const y = Math.min(e.clientY, window.innerHeight - 56)
  groupMenu.value = { groupId: g.id, x: e.clientX, y }
  window.addEventListener('click', closeGroupMenu, { once: true })
  window.addEventListener('keydown', onGroupMenuKey, { once: true })
}

function closeGroupMenu() {
  groupMenu.value = null
  window.removeEventListener('keydown', onGroupMenuKey)
}

function onGroupMenuKey(e) {
  if (e.key === 'Escape') closeGroupMenu()
}

/** 打开某个分组的项目目录（agent 干活的那个目录） */
async function openGroupDir(groupId) {
  closeGroupMenu()
  try {
    await api.openGroupDir(groupId || currentGroupId.value || DEFAULT_GROUP_ID)
  } catch (e) {
    notify(String(e?.message || e))
  }
}

function ensureStream(id) {
  if (!streams[id]) {
    streams[id] = {
      content: '',
      reasoning: '',
      running: false,
      error: '',
      seq: 0,
      /** 当前这一次提问的 id（同一 session 可以有多轮，每轮一个 threadId） */
      threadId: '',
      durationMs: 0,
      inputTokens: 0,
      outputTokens: 0,
      totalTokens: 0,
      /** 本轮开始时间，原生事件不下发耗时，由前端自己算 */
      startedAt: 0,
      /** 本轮结束时刻：侧栏「x分钟前」优先用它，比服务端的 updatedAt（开始时间）准 */
      finishedAt: 0,
      /**
       * 工具调用过程（AgentScope 的 TOOL_CALL_* / TOOL_RESULT_* 事件）。
       * 元素：{ id, name, args, status: running|awaiting|done, result }
       */
      tools: [],
      /**
       * 本轮涉及的文件：由事件流里的 CUSTOM(file) 事件直接喂进来。
       * 元素：{ path, name, size, action, preview, description }
       */
      files: [],
      /** 本轮渲染的卡片：由 CUSTOM(widget) 事件喂进来 */
      widgets: []
    }
  }
  return streams[id]
}

/** 开始新一轮前清空该会话的流式状态 */
function resetStream(id) {
  // 上一轮可能还有没落库的增量，先丢弃，免得被写进新一轮
  clearDelta(id)
  const st = ensureStream(id)
  st.content = ''
  st.reasoning = ''
  st.error = ''
  st.running = true
  st.seq += 1
  st.threadId = ''
  st.durationMs = 0
  st.inputTokens = 0
  st.outputTokens = 0
  st.totalTokens = 0
  st.startedAt = Date.now()
  st.finishedAt = 0
  st.tools = []
  st.files = []
  st.widgets = []
  return st
}

/**
 * 点卡片 → 右侧滑出预览；再点同一张则收起。
 *
 * <p>文件跟着 {@code CUSTOM(file)} 事件走：生成期间前端直接收到，
 * 回看历史时由后端按轮次挂在消息上（{@code MessageView.files}）。
 */
function openPreview(file) {
  previewFile.value = previewFile.value?.path === file.path ? null : file
}

/** 按 toolCallId 找本轮的工具条目（同一条 run 内 id 唯一） */
function findTool(threadId, toolCallId) {
  const st = streams[threadId]
  if (!st || !st.tools) return null
  return st.tools.find((t) => t.id === toolCallId) || null
}

// ---------- 高频增量的批量落库 ----------

/**
 * 回答正文 / 思考过程 / 工具参数都是**逐 token** 推来的。若每个 delta 都直接写响应式
 * 状态，就会触发等量的组件渲染周期（每个周期都要重跑整页 vnode 与 diff）—— 实测能把
 * 主线程占满，表现就是「生成时页面点不动」。
 *
 * 这里把增量先攒进缓冲，最多每 16ms 落到响应式状态一次：渲染次数降一到两个
 * 数量级，视觉上仍是连续出字。所有收尾路径（AGENT_END / 停止 / 新一轮 / 卸载）都必须
 * 先 flush，否则会丢字。
 */
const FLUSH_MS = 16
const deltaBuf = new Map() // threadId -> { content, reasoning, args, results, timer }

function bufFor(threadId) {
  let b = deltaBuf.get(threadId)
  if (!b) {
    b = { content: '', reasoning: '', args: new Map(), results: new Map(), timer: 0 }
    deltaBuf.set(threadId, b)
  }
  return b
}

/** 把缓冲写进响应式状态；幂等，可被收尾路径强制调用 */
function flushDelta(threadId) {
  const b = deltaBuf.get(threadId)
  if (!b) return
  if (b.timer) {
    clearTimeout(b.timer)
    b.timer = 0
  }
  if (b.content) {
    ensureStream(threadId).content += b.content
    b.content = ''
  }
  if (b.reasoning) {
    ensureStream(threadId).reasoning += b.reasoning
    b.reasoning = ''
  }
  if (b.args.size) {
    b.args.forEach((txt, id) => {
      const t = findTool(threadId, id)
      if (t) t.args += txt
    })
    b.args.clear()
  }
  if (b.results.size) {
    b.results.forEach((txt, id) => {
      const t = findTool(threadId, id)
      if (t) t.result += txt
    })
    b.results.clear()
  }
}

function scheduleFlush(threadId, b) {
  if (!b.timer) b.timer = setTimeout(() => flushDelta(threadId), FLUSH_MS)
}

/** 丢弃某会话的未落库增量（删除会话 / 开始新一轮时调用，避免写入已作废的状态） */
function clearDelta(threadId) {
  const b = deltaBuf.get(threadId)
  if (!b) return
  if (b.timer) clearTimeout(b.timer)
  deltaBuf.delete(threadId)
}

// ---------- 分组与会话 ----------

/** 加载全部分组及其会话：一个请求列表 + 每组一个 listSessions，分组数很少 */
async function refreshGroups() {
  const list = (await api.listGroups()) || []
  await Promise.all(list.map(async (w) => {
    try {
      w.sessions = (await api.listSessions(w.id)) || []
    } catch (e) {
      w.sessions = []
      logFrontend('warn', `加载分组「${w.name}」的会话失败: ${e?.message || e}`)
    }
    // 默认全展开：像 WorkBuddy 那样一进来就能看到每个分组下的对话
    if (!(w.id in expanded)) expanded[w.id] = true
  }))
  groups.value = list
  // 当前分组被删 / 首次进入：默认分组永远存在（后端 ensureDefault），拿不到就用第一个
  if (!list.some((w) => w.id === currentGroupId.value)) {
    currentGroupId.value = list.find((w) => w.id === DEFAULT_GROUP_ID)?.id || list[0]?.id || DEFAULT_GROUP_ID
  }
  syncSessions()
  return list
}

/** 把当前分组的会话同步给 sessions（现有逻辑都读它） */
function syncSessions() {
  sessions.value = groups.value.find((w) => w.id === currentGroupId.value)?.sessions || []
}

/** 只刷新当前分组的会话（发消息 / 收尾后调用，不重新拉整个分组树） */
async function refreshSessions() {
  const list = (await api.listSessions(currentGroupId.value)) || []
  const g = groups.value.find((w) => w.id === currentGroupId.value)
  if (g) g.sessions = list
  syncSessions()
}

function toggleGroup(gid) {
  expanded[gid] = !expanded[gid]
}

/**
 * 切分组（对话输入框左边那个下拉）：把右侧切到这个分组的最近一条会话。
 *
 * <p>没有会话就顺手建一条 —— 切分组的目的就是「在这个组里说话」，
 * 让人先看到空面板再去点「新建任务」多一步。
 */
async function pickGroup(gid) {
  if (!gid || gid === currentGroupId.value) return
  currentGroupId.value = gid
  expanded[gid] = true
  syncSessions()
  const first = sessions.value[0]
  if (first) {
    currentId.value = ''
    await openSession(first.sessionId)
  } else {
    await newSession(gid)
  }
}

/**
 * 新建分组：<b>选一个项目目录</b>。
 *
 * <p>分组就是项目目录本身 —— agent 在这个目录里干活，第一次会话时在它下面建
 * agent 的 cwd 就是它。名字默认取目录名，所以这里不问名字。
 *
 * <p>目录由后端弹系统选择框（WebView 里拿不到可靠的本地路径）；浏览器调试态会报错，
 * 那种情况只能提示用户用桌面端。
 */
async function createGroup() {
  let picked
  try {
    picked = await api.pickDirectory()
  } catch (e) {
    notify(`无法打开目录选择框：${e?.message || e}`)
    return
  }
  if (!picked || picked.cancelled || !picked.dir) return
  try {
    const g = await api.createGroup(picked.dir)
    await refreshGroups()
    notify(`已新建分组：${g.name}`)
    await pickGroup(g.id)
  } catch (e) {
    notify(String(e?.message || e))
  }
}

async function openSession(sid) {
  // 从配置页点会话（含当前会话）→ 切回对话页
  if (props.configOpen) emit('config-close')
  if (sid === currentId.value) return
  // 预览窗口是会话内的东西，换会话就收起来，免得看着上一个会话的文件
  previewFile.value = null
  currentId.value = sid
  loadPendingConfirms(sid, currentGroupId.value)
  // 队列是按会话存的：切回来时如果有攒着的消息，补一次出队尝试
  pumpQueue(sid)
}

/** 新建任务：gid 不传时用当前分组；侧栏按钮固定传 default（_workbuddy 语义：不指定分组） */
async function newSession(gid = currentGroupId.value) {
  if (props.configOpen) emit('config-close')
  const s = await api.createSession(gid)
  await refreshGroups()
  currentGroupId.value = gid
  syncSessions()
  currentId.value = s.sessionId
  expanded[gid] = true
}

/** 侧栏删除按钮：会话可能属于非当前分组，先切过去再删 */
async function removeSessionFrom(g, sid) {
  const prev = currentGroupId.value
  currentGroupId.value = g.id
  syncSessions()
  try {
    await removeSession(sid)
  } finally {
    if (currentGroupId.value !== prev && !g.sessions?.length) {
      currentGroupId.value = prev
      syncSessions()
    }
  }
}

async function removeSession(sid) {
  try {
    await ElMessageBox.confirm('这个会话的对话记录会被清空。', '删除会话', {
      type: 'warning',
      confirmButtonText: '删除',
      cancelButtonText: '取消'
    })
  } catch {
    return
  }
  await api.deleteSession(currentGroupId.value, sid)
  // 该会话的未落库增量一并丢弃，否则定时器会把状态又建回来
  clearDelta(sid)
  delete streams[sid]
  delete queue[sid]
  delete paused[sid]
  await refreshSessions()
  if (currentId.value === sid) {
    currentId.value = sessions.value[0]?.sessionId || ''
    if (!currentId.value) await newSession()
  }
}

// ---------- 发送 ----------

/** 该会话该用哪个模型：会话自己记的 → 默认模型（后台会话出队时要按它自己的来） */
function modelFor(sid) {
  const saved = sessions.value.find((s) => s.sessionId === sid)?.modelId
  if (saved && models.value.some((m) => m.id === saved)) return saved
  return currentModelId.value
}

function send(text, attachments = []) {
  // 手动发送即视为「继续」：把停止留下的暂停标记清掉
  delete paused[currentId.value]
  return sendTo(currentId.value, text, false, attachments)
}

/**
 * 往**指定会话**发一轮（当前会话直接发；出队的消息可能是别的会话的）。
 *
 * <p>不依赖 currentId：后台会话跑完后它自己的队列也要能继续出队。
 *
 * @param {boolean} [fromQueue] 是队列自动发出的（要通知 ChatPanel 补一条用户气泡）
 * @returns {Promise<boolean>} 是否真的发出去了（失败时由 pumpQueue 决定怎么收场）
 */
async function sendTo(sid, text, fromQueue = false, attachments = []) {
  if (!sid) {
    notify('请先新建会话')
    return false
  }
  const st = resetStream(sid)
  if (sid === currentId.value) stopping.value = false
  if (fromQueue) queueSent.value = { sid, text, at: Date.now() }

  logFrontend('info', `发送: ws=${currentGroupId.value} session=${sid} 长度=${text.length}`)

  try {
    // 带上该会话的模型：切换后立即生效，同时后端会把它记到该会话上
    const realId = await api.sendRun(currentGroupId.value, sid, text, modelFor(sid), attachments)
    if (realId && realId !== sid) rekey(sid, realId)
    await refreshSessions()
    return true
  } catch (e) {
    st.running = false
    st.error = friendlyError(e?.message || e)
    logFrontend('error', `sendRun 失败: ${e?.message || e}`)
    if (st.error.includes('模型')) notify('请先到「配置 → 模型配置」添加模型并填写 API Key')
    return false
  }
}

/**
 * 后端换了会话 id（新建会话时 sessionId 会用新建的那个）时，把挂在旧 id 上的东西搬过去。
 * 漏搬一样就会出问题：状态搬了队列没搬 → 队列消失。
 */
function rekey(from, to) {
  if (streams[from]) {
    streams[to] = streams[from]
    delete streams[from]
  }
  if (queue[from]) {
    queue[to] = queue[from]
    delete queue[from]
  }
  if (paused[from]) {
    paused[to] = true
    delete paused[from]
  }
  // 等重载的出队标记是按会话 id 记的，id 变了也得跟着搬（见 finishTurn）
  if (pendingPump.delete(from)) pendingPump.add(to)
  if (currentId.value === from) currentId.value = to
}

// ---------- 待发送队列 ----------

function enqueue(text, attachments = []) {
  const sid = currentId.value
  if (!sid) {
    notify('请先新建会话')
    return
  }
  const list = queue[sid] || (queue[sid] = [])
  if (list.length >= 20) {
    notify('队列最多 20 条，先处理几条再排')
    return
  }
  list.push({ id: qid(), text, attachments })
  logFrontend('info', `入队：session=${sid} 长度${text.length} 附件${attachments.length} 队列=${list.length}`)
}

/** 插队：挪到队首，下一条就发它 */
function queueTop(id) {
  const list = queue[currentId.value]
  if (!list) return
  const i = list.findIndex((x) => x.id === id)
  if (i <= 0) return
  const [it] = list.splice(i, 1)
  list.unshift(it)
  notify('已插队到最前面')
}

function queueEdit({ id, text }) {
  const it = queue[currentId.value]?.find((x) => x.id === id)
  if (it) it.text = text
}

/** 取消一条排队消息（若已出队发出去了就无效 —— 那时该用「停止」） */
function queueRemove(id) {
  const sid = currentId.value
  const list = queue[sid]
  if (!list) return
  const i = list.findIndex((x) => x.id === id)
  if (i < 0) return
  list.splice(i, 1)
  if (!list.length) delete queue[sid]
  notify('已取消这条排队消息')
}

function queueReorder({ from, to }) {
  const list = queue[currentId.value]
  if (!list || from < 0 || from >= list.length) return
  const [it] = list.splice(from, 1)
  list.splice(Math.max(0, Math.min(list.length, to)), 0, it)
}

/**
 * 本轮收尾的唯一入口：AGENT_END、CUSTOM(stream_error) 两条路都走这里。
 *
 * <p>三件事：把 `running` 落下来、必要时递增 `seq`（触发 ChatPanel 重载权威历史）、
 * 再放行队列。**顺序不能乱，也不能挤在同一个 tick 里** —— 立刻出队的话，下一轮一进
 * {@link sendTo} 就把 `running` 又置回 true 并递增 `seq`，而 ChatPanel 那条
 * 「seq 变化 → 重载」带 `!running` 守卫，于是这次重载整个被顶掉：
 * 上一轮的回答既不在流里（已被 resetStream 清空）、也不在重载后的历史里（压根没重载），
 * 界面上就整条消失，直到下一轮结束才突然冒出来。
 * 所以这里只登记「等重载完成」，由 {@link onHistoryReloaded} 回来放行。
 */
/** 本轮 threadId（从流式状态里取，确认恢复要靠它续写同一个文件） */
function runThreadIdOf(sid) {
  return streams[sid]?.threadId || ''
}

/** 历史气泡上的确认按钮：把 replyId + toolCalls 交给弹框；决定只读还是可作答 */
function openConfirm({ confirm, threadId }) {
  if (!confirm) return
  // toggle：点已打开的那条就收起表单
  if (activeConfirm.value && activeConfirm.value.confirm?.replyId === confirm.replyId) {
    closeConfirm()
    return
  }
  // 同一条实时 ASK 已提交过就不再打开（防历史未重载时 answered=false 的旧数据弹出空表单）；
  // 但历史快照（readonly）允许打开查看当时的答案。
  if (!confirm.answered && confirm.replyId && handledConfirmIds.has(confirm.replyId)) return
  const tid = threadId || confirm.threadId || runThreadIdOf(currentId.value)
  activeConfirm.value = {
    confirm: { ...confirm, threadId: tid },
    threadId: tid,
    readonly: !!confirm.answered,
    groupId: currentGroupId.value,
    sessionId: currentId.value,
    modelId: modelFor(currentId.value)
  }
}

/** 用户点右上角 × 主动收起表单：本轮仍挂起，允许从历史气泡的「等待确认」重新打开 */
function closeConfirm() {
  const c = activeConfirm.value?.confirm
  if (c?.replyId) handledConfirmIds.delete(c.replyId)
  activeConfirm.value = null
}

/** 用户提交决策后：关弹框，重订阅同一 threadId 续读恢复事件 */
async function onConfirmDone({ threadId, replyId }) {
  if (replyId) handledConfirmIds.add(replyId)
  activeConfirm.value = null
  if (threadId) {
    try { await api.resumeStreamReader(currentId.value, threadId) } catch (e) { /* 订阅失败不阻塞 */ }
  }
  // 权威历史重载由 ChatPanel 自己的 seq 监听触发，这里不用再做什么
}

/** 打开会话时拉一次未答确认：重启/切会话后表单要能重新出现 */
async function loadPendingConfirms(sid, gid) {
  try {
    const list = await api.listInterrupts(gid, sid)
    if (!list?.length) return
    const first = list[0]
    const threadId = first.threadId
    const st = ensureStream(sid)
    st.threadId = threadId
    if (!activeConfirm.value) {
      activeConfirm.value = {
        confirm: {
          replyId: first.replyId,
          threadId,
          toolCalls: first.toolCalls || [],
          answered: false,
          decisions: {}
        },
        threadId,
        readonly: false,
        groupId: gid,
        sessionId: sid,
        modelId: modelFor(sid)
      }
    }
  } catch (e) {
    // 没有待确认是常态，不打扰用户
  }
}

function finishTurn(sid) {
  const st = ensureStream(sid)
  // AGENT_END 与 stream_error 可能对同一轮各报一次结束，只认第一次
  if (!st.running) return
  st.running = false
  st.finishedAt = Date.now()
  st.seq += 1
  if (sid === currentId.value) {
    // 当前会话有面板，等它重载完；后台会话没人看，直接出队
    pendingPump.add(sid)
  } else {
    pumpQueue(sid)
  }
}

/** ChatPanel 重载完权威历史：这会儿出队才不会把那次重载顶掉 */
function onHistoryReloaded(sid) {
  if (pendingPump.delete(sid)) pumpQueue(sid)
}

/**
 * 队列泵：把某会话排队的第一条发出去。
 *
 * <p>三个前置条件缺一不可 —— 不在生成中、没有因「停止」而暂停、队列非空。
 * 同时只能有一条在途：{@link sendTo} 一进去就 `running = true`，后面的调用自然落空。
 *
 * <p>发失败时把这条**放回队首**并暂停整个队列：否则失败一次就出队一条，
 * 一个配错模型的会话能把整队消息一条条烧光，用户还只看到最后一处报错。
 */
async function pumpQueue(sid) {
  const list = queue[sid]
  if (!list || !list.length) return
  if (paused[sid]) return
  if (streams[sid]?.running) return
  const next = list.shift()
  if (!list.length) delete queue[sid]
  logFrontend('info', `出队发送：session=${sid} 剩余=${list.length}`)
  const ok = await sendTo(sid, next.text, true, next.attachments || [])
  if (!ok) {
    const cur = queue[sid] || (queue[sid] = [])
    cur.unshift(next)
    paused[sid] = true
    notify('队列发送失败，已暂停；处理完报错后点「继续发送」')
  }
}

/** 点「继续发送」：解除暂停并立刻尝试出队 */
function resumeQueue() {
  const sid = currentId.value
  if (!sid) return
  delete paused[sid]
  pumpQueue(sid)
}

async function stop() {
  const sid = currentId.value
  stopping.value = true
  // 队列里还有消息就先标暂停：这一轮结束后 AGENT_END 一到，队列会自己往下发，
  // 那种「按了停止却接着冒出下一条」的行为是错的。暂停后等用户点「继续发送」。
  if (queue[sid]?.length) paused[sid] = true
  try {
    await api.stopStream(currentGroupId.value, sid)
  } finally {
    // 中断时刻可能还有没落库的增量，收尾前先补齐
    flushDelta(sid)
    stopping.value = false
  }
}

onMounted(async () => {
  // 侧栏的「x分钟前」：30 秒推一次就够，不需要跟秒
  agoTimer = setInterval(() => {
    now.value = Date.now()
  }, 30000)
  try {
    // 模型列表先加载：会话的模型选择依赖它才知道默认是哪个
    await loadModels()
    // 进门先进默认分组：未指定分组的对话都记在它下面（后端建 default 文件夹）
    currentGroupId.value = DEFAULT_GROUP_ID
    await refreshGroups()
    // 走 openSession 而不是直接赋值：它内部会拉 pending 表单。
    // 之前首屏直接赋值绕过了这一步，导致「第一个会话就挂起」时表单不出现，切一次对话才加载。
    if (!sessions.value.length) await newSession()
    else await openSession(sessions.value[0].sessionId)
    expanded[currentGroupId.value] = true
    // 队列是内存里的（刷新即空），这里兜一下「刚进界面就出队」的路径
    pumpQueue(currentId.value)
  } catch (e) {
    logFrontend('error', `加载会话失败: ${e?.message || e}`)
  }

  // AgentScope 原生事件流：事件名就是 AgentEventType（见 api/bridge.js 的 sendRun）。
  // sessionId 标识同一上下文窗口的会话，threadId 标识这一次提问。
  offs = [
    onEvent('agent:AGENT_START', (p) => {
      if (!p.sessionId || p.source) return
      const st = ensureStream(p.sessionId)
      st.running = true
      st.error = ''
      st.threadId = p.threadId || st.threadId
    }),
    onEvent('agent:TEXT_BLOCK_DELTA', (p) => {
      if (!p.sessionId) return
      // 状态变更走缓冲，不要在事件回调里直接改响应式状态（见「高频增量的批量落库」）
      const st = ensureStream(p.sessionId)
      if (!st.running) st.running = true
      const b = bufFor(p.sessionId)
      b.content += p.delta || ''
      scheduleFlush(p.sessionId, b)
    }),
    onEvent('agent:THINKING_BLOCK_DELTA', (p) => {
      if (!p.sessionId) return
      const st = ensureStream(p.sessionId)
      if (!st.running) st.running = true
      const b = bufFor(p.sessionId)
      b.reasoning += p.delta || ''
      scheduleFlush(p.sessionId, b)
    }),
    onEvent('agent:TOOL_CALL_START', (p) => {
      if (!p.sessionId) return
      // 工具相关事件都低频：先落库再处理，保证与增量之间的顺序
      flushDelta(p.sessionId)
      ensureStream(p.sessionId).tools.push({
        id: p.toolCallId,
        name: p.toolCallName,
        args: '',
        status: 'running',
        result: ''
      })
    }),
    onEvent('agent:TOOL_CALL_DELTA', (p) => {
      if (!p.sessionId || !p.delta) return
      // 参数也是逐字推的，同样走缓冲
      const b = bufFor(p.sessionId)
      b.args.set(p.toolCallId, (b.args.get(p.toolCallId) || '') + p.delta)
      scheduleFlush(p.sessionId, b)
    }),
    onEvent('agent:TOOL_CALL_END', (p) => {
      if (!p.sessionId) return
      flushDelta(p.sessionId)
      const t = findTool(p.sessionId, p.toolCallId)
      // 参数流结束，进入「等待结果」态
      if (t && t.status === 'running') t.status = 'awaiting'
    }),
    onEvent('agent:TOOL_RESULT_START', (p) => {
      if (!p.sessionId) return
      flushDelta(p.sessionId)
      const t = findTool(p.sessionId, p.toolCallId)
      if (t) {
        t.status = 'awaiting'
        t.result = ''
      }
    }),
    onEvent('agent:TOOL_RESULT_TEXT_DELTA', (p) => {
      if (!p.sessionId || !p.delta) return
      const b = bufFor(p.sessionId)
      b.results.set(p.toolCallId, (b.results.get(p.toolCallId) || '') + p.delta)
      scheduleFlush(p.sessionId, b)
    }),
    onEvent('agent:TOOL_RESULT_END', (p) => {
      if (!p.sessionId) return
      flushDelta(p.sessionId)
      const t = findTool(p.sessionId, p.toolCallId)
      // 文件卡片不在这里拉：后端会在同一轮事件流里追加 CUSTOM(file)，由下面那个分支收
      if (t) t.status = 'done'
    }),
    onEvent('agent:MODEL_CALL_END', (p) => {
      if (!p.sessionId || p.source || !p.usage) return
      const st = ensureStream(p.sessionId)
      // 原生事件自带的 ChatUsage 就是最新累计值，直接取
      if (p.usage.inputTokens != null) st.inputTokens = p.usage.inputTokens
      if (p.usage.outputTokens != null) st.outputTokens = p.usage.outputTokens
      if (p.usage.totalTokens != null) st.totalTokens = p.usage.totalTokens
    }),
    onEvent('agent:AGENT_END', (p) => {
      if (!p.sessionId || p.source) return
      // 先落库：最后几个 token 可能还躺在缓冲里，不 flush 会少字
      flushDelta(p.sessionId)
      const st = ensureStream(p.sessionId)
      st.tools.forEach((t) => {
        if (t.status !== 'done') t.status = 'done'
      })
      if (st.startedAt) st.durationMs = Date.now() - st.startedAt
      refreshSessions()
      // 收尾 + 重载权威历史 + 放行队列，顺序与原因见 finishTurn
      finishTurn(p.sessionId)
    }),
    onEvent('agent:REQUIRE_USER_CONFIRM', (p) => {
      if (!p.sessionId || p.source) return
      // 已提交过的不再弹（事件重放 / 双订阅时同一 replyId 会来第二次）
      if (!p.replyId || handledConfirmIds.has(p.replyId)) return
      const calls = p.toolCalls || []
      if (!calls.length) return
      // 实时到的确认一定是可作答的；threadId 事件自带，回退到本轮 run 映射（提交时必须带上）
      const tid = p.threadId || runThreadIdOf(p.sessionId)
      activeConfirm.value = {
        confirm: { replyId: p.replyId, threadId: tid, toolCalls: calls, answered: false, decisions: {} },
        threadId: tid,
        readonly: false,
        groupId: currentGroupId.value,
        sessionId: p.sessionId,
        modelId: modelFor(p.sessionId)
      }
    }),
    onEvent('agent:CUSTOM', (p) => {
      if (!p.sessionId || p.source) return
      // 自定义事件三种：文件产出（CUSTOM(file)）、流故障（CUSTOM(stream_error)）、
      // 结束标记（CUSTOM(stream_end)，只告诉后端读者「不会再有事件了」，界面不用管）
      if (p.name === 'file') {
        const f = p.value || {}
        if (!f.path) return
        const st = ensureStream(p.sessionId)
        const list = st.files || (st.files = [])
        const action = f.action || ''
        // 制品区只显示最终结果（与后端 MessageView 的 finalFiles 规则一致）：
        //   delivered（模型显式交付）优先；没有交付时只留最后一次写入/编辑；
        //   读取文件一律不进制品。
        if (action === 'read') return
        if (action === 'delivered') {
          // 一旦出现正式交付，之前那些中间产物全部让位
          for (let i = list.length - 1; i >= 0; i--) {
            if (list[i].action !== 'delivered') list.splice(i, 1)
          }
        } else {
          // write / edit：本轮已有交付就忽略；否则只保留最新这一个
          if (list.some((x) => x.action === 'delivered')) return
          list.length = 0
        }
        // 同一轮同名文件被重写：删掉旧条目再追加，卡片只留最新那份
        const i = list.findIndex((x) => x.path === f.path)
        if (i >= 0) list.splice(i, 1)
        list.push({
          path: f.path,
          name: f.name || f.path,
          size: Number(f.size) || 0,
          action,
          preview: f.preview || 'none',
          description: f.description || ''
        })
        return
      }
      if (p.name === 'widget') {
        const w = p.value || {}
        if (!w.code) return
        const st = ensureStream(p.sessionId)
        st.widgets.push({
          key: `${Date.now()}-${Math.random().toString(36).slice(2, 7)}`,
          title: w.title || '',
          code: w.code
        })
        return
      }
      if (p.name !== 'stream_error') return
      flushDelta(p.sessionId)
      const st = ensureStream(p.sessionId)
      // 界面上只给一句人话；原始异常（可能是一整段英文 JSON）只进日志
      const raw = p.value?.message || ''
      st.error = friendlyError(raw)
      logFrontend('error', `生成失败: ${raw || st.error}`)
      // 出错也要收尾并放行队列，否则剩下的消息永远发不出去
      finishTurn(p.sessionId)
    })
  ]

  // 上面有 await：若组件在这期间已被卸载，onUnmounted 跑的时候 offs 还是空的，
  // 这批订阅就会永久留在事件总线上（下次再进界面又多一套，事件被重复消费）。
  // 这里补一次退订。
  if (unmounted) {
    offs.forEach((off) => typeof off === 'function' && off())
    offs = []
  }
})

onUnmounted(() => {
  unmounted = true
  clearInterval(agoTimer)
  offs.forEach((off) => typeof off === 'function' && off())
  // 缓冲区里的定时器必须清掉，否则组件卸载后仍会往已废弃的 streams 上写
  deltaBuf.forEach((b) => {
    if (b.timer) clearTimeout(b.timer)
  })
  deltaBuf.clear()
})
</script>

<template>
  <div class="app">
    <aside class="sidebar">
      <div class="side-actions">
        <el-button type="primary" class="full" @click="newSession(DEFAULT_GROUP_ID)">
          新建任务
        </el-button>
        <el-button class="full" @click="createGroup">选择目录建分组</el-button>
      </div>

      <!-- 分组树：分组 → 该组的一组对话；点对话看完整记录 -->
      <el-scrollbar class="group-tree">
        <div v-for="g in groups" :key="g.id" class="group">
          <div class="group-head" @click="toggleGroup(g.id)">
            <span class="caret">{{ expanded[g.id] ? '▾' : '▸' }}</span>
            <span
              class="group-name"
              :title="g.projectDir || g.name"
              @contextmenu.prevent="openGroupMenu(g, $event)"
            >{{ g.name }}</span>
            <span v-if="g.id === DEFAULT_GROUP_ID" class="group-badge">默认</span>
            <el-button text size="small" title="在此分组新建任务" @click.stop="newSession(g.id)">
              ＋
            </el-button>
          </div>

          <div v-if="expanded[g.id]" class="session-list">
            <div
              v-for="s in (showAllSessions[g.id] ? g.sessions : (g.sessions || []).slice(0, 5))"
              :key="s.sessionId"
              class="session-item"
              :class="{ active: s.sessionId === currentId && g.id === currentGroupId }"
              @click="currentGroupId = g.id; syncSessions(); openSession(s.sessionId)"
            >
              <span class="title">{{ s.title || '新会话' }}</span>
              <span v-if="streams[s.sessionId]?.running" class="dot" title="正在回答"></span>
              <span v-else class="ago">{{ agoOf(s, streams[s.sessionId]) }}</span>
              <el-button
                text
                size="small"
                class="del"
                title="删除"
                @click.stop="removeSessionFrom(g, s.sessionId)"
              >
                ×
              </el-button>
            </div>
            <div
              v-if="(g.sessions?.length || 0) > 5"
              class="more-sessions"
              @click="showAllSessions[g.id] = !showAllSessions[g.id]"
            >
              {{ showAllSessions[g.id] ? '收起' : `查看更多(${g.sessions.length - 5})` }}
            </div>
            <div v-if="!g.sessions?.length" class="empty-tip">暂无对话</div>
          </div>
        </div>
      </el-scrollbar>

      <!-- 左下角用户块：点开是「打开日志 / 配置 / 退出登录」，仿 WorkBuddy -->
      <el-dropdown class="side-user" trigger="click" placement="top-start" popper-class="user-menu">
        <button class="user-btn" type="button">
          <span class="user-avatar">{{ userInitial }}</span>
          <span class="user-name">{{ userName }}</span>
          <span class="user-more">⋯</span>
        </button>
        <template #dropdown>
          <el-dropdown-menu>
            <el-dropdown-item @click="api.openLogDir()">打开日志</el-dropdown-item>
            <el-dropdown-item @click="emit('config')">配置</el-dropdown-item>
            <el-dropdown-item divided @click="emit('logout')">退出登录</el-dropdown-item>
          </el-dropdown-menu>
        </template>
      </el-dropdown>
    </aside>

    <main class="main">
      <header class="topbar">
        <div class="topbar-title">
          <el-button v-if="configOpen" text size="small" class="back-btn" @click="backFromConfig">← 返回对话</el-button>
          <span>{{ configOpen ? '' : (currentSession?.title || '新任务') }}</span>
        </div>

        <div class="topbar-meta">
          <span class="group-chip" :title="currentGroup?.projectDir || ''">
            {{ currentGroup?.name || '默认分组' }}
          </span>
        </div>
      </header>

      <div class="body-row">
        <!-- 配置页直接渲染在右侧主区（不再弹窗）；左侧分组树保留 -->
        <ConfigCenter v-if="configOpen" @dirty-change="configDirty = $event" />

        <div v-else class="chat-col">
          <el-alert
            v-if="currentStream?.error"
            type="error"
            :closable="false"
            class="status"
            show-icon
          >
            <template #title>
              <span class="status-text">
                {{ currentStream.error }}
                <el-button text size="small" @click="api.openLogDir()">查看日志</el-button>
              </span>
            </template>
          </el-alert>

          <ChatPanel
            :group-id="currentGroupId"
            :session-id="currentId"
            :stream="currentStream"
            :stopping="stopping"
            :models="models"
            :model-id="currentModelId"
            :balance="balance"
            :preview-path="previewFile?.path || ''"
            :queue="currentQueue"
            :queue-sent="queueSent"
            :queue-paused="!!paused[currentId]"
            :active-confirm="activeConfirm && currentId === activeConfirm.sessionId ? activeConfirm : null"
            :active-reply-id="activeConfirm && currentId === activeConfirm.sessionId ? (activeConfirm.confirm?.replyId || '') : ''"
            @send="send"
            @stop="stop"
            @pick-model="pickModel"
            @refresh-balance="loadBalance"
            @notify="notify"
            @preview="openPreview"
            @enqueue="enqueue"
            @queue-top="queueTop"
            @queue-edit="queueEdit"
            @queue-remove="queueRemove"
            @queue-reorder="queueReorder"
            @queue-resume="resumeQueue"
            @reloaded="onHistoryReloaded"
            @confirm="openConfirm"
            @confirm-done="onConfirmDone"
            @confirm-close="closeConfirm"
          />
        </div>

        <FilePreviewDrawer v-if="!configOpen" :file="previewFile" @close="previewFile = null" @notify="notify" />
      </div>
    </main>

    <!-- 分组右键菜单：贴鼠标位置，只有「打开项目目录」 -->
    <div
      v-if="groupMenu"
      class="ctx-menu"
      :style="{ left: groupMenu.x + 'px', top: groupMenu.y + 'px' }"
    >
      <button class="ctx-item" type="button" @click="openGroupDir(groupMenu.groupId)">
        打开项目目录
      </button>
    </div>
  </div>
</template>

<style scoped>
/*
 * 版式：左侧 260px 导航 + 右侧内容，全部靠 1px 分隔线与底色差分层，不用卡片阴影。
 * 侧栏底色比主区深一档（--bg-sidebar），骨架感来自明度差而不是边框粗细。
 */
.app {
  display: flex;
  height: 100%;
  background: var(--bg);
}

/* ---------- 侧栏 ---------- */

.sidebar {
  width: 260px;
  flex: 0 0 260px;
  display: flex;
  flex-direction: column;
  background: var(--bg-sidebar);
  border-right: 1px solid var(--border);
  padding: 16px 12px 12px;
  gap: 14px;
}

.side-actions {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.side-actions .full {
  width: 100%;
  margin-left: 0;
  height: 34px;
  border-radius: 9px;
  font-size: 14px;
}

/* 次按钮：透明底 + 悬停才出现底色，避免两个实心按钮抢视线 */
.side-actions .full:not(.el-button--primary) {
  background: transparent;
  border-color: var(--border);
  color: var(--text-2);
}

.side-actions .full:not(.el-button--primary):hover {
  background: rgba(38, 36, 31, 0.04);
  border-color: var(--border-strong);
  color: var(--text);
}

/* 分组树占满剩余高度，内部由 el-scrollbar 滚 */
.group-tree {
  flex: 1;
  min-height: 0;
}

.group {
  margin-bottom: 14px;
}

.group-head {
  display: flex;
  align-items: center;
  gap: 4px;
  padding: 4px 6px;
  cursor: pointer;
  color: var(--text-2);
  border-radius: 7px;
  user-select: none;
}

.group-head:hover {
  background: rgba(38, 36, 31, 0.04);
}

.group-head .caret {
  font-size: 9px;
  width: 10px;
  flex: none;
  color: var(--text-3);
}

.group-name {
  flex: 1;
  font-size: 13.5px;
  font-weight: 600;
  letter-spacing: 0.3px;
  color: var(--text-2);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

/* 「默认」做成角标文字：不用 el-tag，标签底色会打破侧栏的单一色调 */
.group-badge {
  flex: none;
  font-size: 11px;
  line-height: 1;
  padding: 2px 5px;
  border-radius: 4px;
  color: var(--text-3);
  border: 1px solid var(--border-strong);
}

.group-head .el-button {
  height: 20px;
  padding: 0 4px;
  color: var(--text-3);
  opacity: 0;
  font-size: 14px;
}

.group-head:hover .el-button {
  opacity: 1;
}

.group-head .el-button:hover {
  color: var(--text);
  background: rgba(38, 36, 31, 0.06);
}

.session-list {
  display: flex;
  flex-direction: column;
  gap: 1px;
  margin-top: 2px;
}

.session-item {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 7px 8px 7px 20px;
  border-radius: 7px;
  cursor: pointer;
  color: var(--text-2);
  transition: background 0.12s, color 0.12s;
}

.session-item:hover {
  background: rgba(38, 36, 31, 0.045);
  color: var(--text);
}

/* 选中项：白底 + 极淡外描边，像从侧栏浮起来的一张纸 */
.session-item.active {
  background: var(--panel);
  color: var(--text);
  box-shadow: 0 0 0 1px var(--border), 0 1px 2px rgba(38, 36, 31, 0.04);
}

.session-item .title {
  flex: 1;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 14px;
  font-weight: 450;
}

.session-item.active .title {
  font-weight: 550;
}

.session-item .del {
  opacity: 0;
  font-size: 15px;
  line-height: 1;
  padding: 0 4px;
  color: var(--text-3);
}

.session-item:hover .del {
  opacity: 1;
}

.session-item .del:hover {
  color: var(--danger);
  background: transparent;
}

/* 生成中：11px 的旋转环 —— 纯色圆点看着像「有未读」，转起来才是「正在进行」 */
.dot {
  width: 11px;
  height: 11px;
  flex: none;
  border-radius: 50%;
  border: 1.5px solid var(--border-strong);
  border-top-color: var(--accent);
  animation: spin 0.9s linear infinite;
}

/* 完成后的相对时间：比标题弱一档，悬停时让位给删除按钮 */
.session-item .ago {
  flex: none;
  font-size: 11.5px;
  letter-spacing: 0.2px;
  color: var(--text-3);
  font-variant-numeric: tabular-nums;
}

.session-item:hover .ago {
  display: none;
}

.empty-tip {
  color: var(--text-3);
  font-size: 13px;
  padding: 8px 0 8px 20px;
}

/* 分组会话超过 5 条时的「查看更多(n) / 收起」：跟会话项同一缩进，弱一点的强调色 */
.more-sessions {
  color: var(--accent, #409eff);
  font-size: 12.5px;
  padding: 6px 0 6px 20px;
  cursor: pointer;
  user-select: none;
}

.more-sessions:hover {
  text-decoration: underline;
}

/* ---------- 主区 ---------- */

.main {
  flex: 1;
  display: flex;
  flex-direction: column;
  min-width: 0;
  background: var(--bg);
}

.topbar {
  height: 50px;
  flex: 0 0 50px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 0 18px 0 22px;
  border-bottom: 1px solid var(--border);
}

.topbar-title {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 14.5px;
  font-weight: 550;
  color: var(--text);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.topbar-meta {
  display: flex;
  align-items: center;
  gap: 6px;
  flex: none;
}

/* 分组名做成只读小徽标，视觉层级弱于标题 */
.group-chip {
  font-size: 12.5px;
  line-height: 1;
  padding: 5px 8px;
  border-radius: 6px;
  color: var(--text-3);
  border: 1px solid var(--border);
  max-width: 180px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.body-row {
  flex: 1;
  display: flex;
  min-height: 0;
}

.chat-col {
  flex: 1;
  display: flex;
  flex-direction: column;
  min-width: 0;
  min-height: 0;
}

/* 状态条：贴顶的一条细提示，不做成整块 alert（会打断阅读） */
.status {
  border-radius: 0;
  border: none;
  border-bottom: 1px solid var(--border);
  background: var(--panel-2);
  padding: 7px 22px;
}

.status :deep(.el-alert__content) {
  padding: 0;
}

.status :deep(.el-alert__icon) {
  width: 14px;
  margin-right: 8px;
}

.status-text {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  font-size: 13.5px;
  color: var(--text-2);
}

.spinner {
  width: 10px;
  height: 10px;
  border-radius: 50%;
  border: 1.5px solid var(--border-strong);
  border-top-color: var(--accent);
  animation: spin 0.9s linear infinite;
}

@keyframes spin {
  to {
    transform: rotate(360deg);
  }
}

/* ---------- 左下角用户块 ---------- */

/* 一条分隔线把「导航区」和「账户区」切开 */
.side-user {
  flex: none;
  padding-top: 10px;
  border-top: 1px solid var(--border);
}

.user-btn {
  width: 100%;
  display: flex;
  align-items: center;
  gap: 9px;
  padding: 6px 8px;
  border: none;
  border-radius: 9px;
  background: transparent;
  cursor: pointer;
  font: inherit;
  color: var(--text-2);
  text-align: left;
}

.user-btn:hover {
  background: rgba(38, 36, 31, 0.05);
  color: var(--text);
}

.user-avatar {
  width: 24px;
  height: 24px;
  flex: none;
  display: flex;
  align-items: center;
  justify-content: center;
  border-radius: 50%;
  background: var(--accent-soft);
  color: var(--accent);
  font-size: 12.5px;
  font-weight: 600;
  text-transform: uppercase;
}

.user-name {
  flex: 1;
  font-size: 14px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

/* 悬停才显形的提示点，平时不抢视线 */
.user-more {
  flex: none;
  font-size: 14px;
  line-height: 1;
  color: var(--text-3);
  letter-spacing: 1px;
  opacity: 0;
  transition: opacity 0.12s;
}

.user-btn:hover .user-more {
  opacity: 1;
}

/* ---------- 分组右键菜单 ---------- */

/* fixed + clientX/clientY：贴着鼠标出现，不受侧栏滚动影响 */
.ctx-menu {
  position: fixed;
  z-index: 3000;
  min-width: 148px;
  padding: 5px;
  background: var(--panel);
  border: 1px solid var(--border);
  border-radius: 8px;
  box-shadow: 0 6px 20px rgba(38, 36, 31, 0.12);
}

.ctx-item {
  display: block;
  width: 100%;
  padding: 7px 10px;
  border: none;
  border-radius: 6px;
  background: transparent;
  cursor: pointer;
  font: inherit;
  font-size: 13.5px;
  color: var(--text-2);
  text-align: left;
}

.ctx-item:hover {
  background: rgba(38, 36, 31, 0.055);
  color: var(--text);
}
</style>
