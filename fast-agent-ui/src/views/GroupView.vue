<script setup>
import { computed, onMounted, onUnmounted, reactive, ref } from 'vue'
import { api, logFrontend, onEvent } from '../api/bridge'
import { confirmDialog } from '../utils/confirm'
import ChatPanel from '../components/ChatPanel.vue'
import FilePreviewDrawer from '../components/FilePreviewDrawer.vue'

const emit = defineEmits(['logout', 'config'])

/** 默认分组 id，与后端 AppConstants.DEFAULT_GROUP_ID 一致：新建任务未指定分组时落这里 */
const DEFAULT_GROUP_ID = 'default'

/**
 * 所有分组及其会话。名词约定：
 * - 分组（group）——界面概念，左侧树里的节点，点开是一组对话；后端对应一条 group 登记。
 * - 工作空间（workspace）——AgentScope 概念，即 ~/.jagent/<userId>/workspace/ 这个数据空间；
 *   记忆、技能、工具配置由框架放在这里，同一用户的所有分组共用，界面上不直接暴露这个词。
 * - 对话（session）——分组内的一次会话，对应 AgentScope 的 sessionId。
 *
 * <p>界面模仿 WorkBuddy：左侧「新建任务」+ 分组树，每个分组展开是该组的一组对话，
 * 点某条对话就在右侧看它的完整记录。后端保证每个用户都有 default 分组，
 * 承载未指定分组的会话。
 */
const groups = ref([]) // [{ id, name, ... , sessions: [...] }]
const expanded = reactive({}) // groupId -> 是否展开，默认全展开
const sessions = ref([]) // 当前分组的会话（保持既有逻辑：currentSession/modelFor 都读它）
const currentGroupId = ref(DEFAULT_GROUP_ID)
const currentId = ref('')
const streams = reactive({}) // sessionId -> { content, reasoning, running, error, seq }
const stopping = ref(false)
const toast = ref('')
/** 可选的模型列表（来自模型配置） */
const models = ref([])

const showRecords = ref(false)
const records = ref(null)
const loadingRecords = ref(false)
const showMenu = ref(false)
/** 右侧预览中的文件（来自卡片点击）；null = 收起 */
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
let toastTimer = null
/** 本组件是否已卸载：onMounted 里有 await，订阅要等 await 之后才注册，见 onMounted 末尾 */
let unmounted = false

/**
 * 会产出文件卡片的工具：交付成品 + 文件类操作。
 * 其他工具（搜索、命令、记忆…）不影响文件列表，没必要每次都拉一遍接口。
 */
const FILE_TOOLS = new Set(['deliver_artifact', 'read_file', 'write_file', 'edit_file'])

const currentSession = computed(
  () => sessions.value.find((s) => s.sessionId === currentId.value) || null
)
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
  } catch (e) {
    logFrontend('warn', `加载模型列表失败: ${e?.message || e}`)
  }
}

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

function notify(msg) {
  toast.value = msg
  clearTimeout(toastTimer)
  toastTimer = setTimeout(() => (toast.value = ''), 3000)
}

/** 打开当前分组的数据目录（<用户目录>/.jagent/<u>/group/<groupId>/，含会话列表与交付文件） */
async function openGroupDir() {
  try {
    await api.openGroupDir(currentGroupId.value)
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
      /**
       * 工具调用过程（AgentScope 的 TOOL_CALL_* / TOOL_RESULT_* 事件）。
       * 元素：{ id, name, args, status: running|awaiting|done, result }
       */
      tools: [],
      /**
       * 本轮涉及的文件（模型调 deliver_artifact 交付的 + 被读/写/改过的）。
       * 由 refreshFiles() 拉取，只留本轮产生的那些。
       */
      files: []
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
  st.tools = []
  st.files = []
  return st
}

/**
 * 拉一次本会话涉及的文件（交付物 + 读/写/改过的），把**本轮**新产生的挑出来放进流式状态。
 *
 * 为什么按 startedAt 过滤：接口返回的是整个会话的（历史卡片由 ChatPanel 在 load() 里
 * 按时间挂到各自回答下），而这里只负责「正在生成/刚生成完的这一轮」，
 * 全量塞进来会让当前回答下面出现一堆往轮次的文件。
 */
async function refreshFiles(sessionId) {
  const st = streams[sessionId]
  if (!st) return
  try {
    const list = (await api.listFiles(currentGroupId.value, sessionId)) || []
    const since = st.startedAt || 0
    st.files = since ? list.filter((f) => (f.createdAt || 0) >= since) : list
  } catch (e) {
    logFrontend('warn', `加载文件列表失败: ${e?.message || e}`)
  }
}

/** 点卡片 → 右侧滑出预览；再点同一张则收起 */
function openPreview(file) {
  previewFile.value = previewFile.value?.id === file.id ? null : file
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

async function openSession(sid) {
  if (sid === currentId.value) return
  // 预览窗口是会话内的东西，换会话就收起来，免得看着上一个会话的文件
  previewFile.value = null
  currentId.value = sid
  // 队列是按会话存的：切回来时如果有攒着的消息，补一次出队尝试
  pumpQueue(sid)
}

/** 新建任务：gid 不传时用当前分组；侧栏按钮固定传 default（_workbuddy 语义：不指定分组） */
async function newSession(gid = currentGroupId.value) {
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
  const ok = await confirmDialog('删除这个会话？对话记录会被清空。', {
    title: '删除会话',
    confirmText: '删除'
  })
  if (!ok) return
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

function send(text) {
  // 手动发送即视为「继续」：把停止留下的暂停标记清掉
  delete paused[currentId.value]
  return sendTo(currentId.value, text)
}

/**
 * 往**指定会话**发一轮（当前会话直接发；出队的消息可能是别的会话的）。
 *
 * <p>不依赖 currentId：后台会话跑完后它自己的队列也要能继续出队。
 *
 * @param {boolean} [fromQueue] 是队列自动发出的（要通知 ChatPanel 补一条用户气泡）
 * @returns {Promise<boolean>} 是否真的发出去了（失败时由 pumpQueue 决定怎么收场）
 */
async function sendTo(sid, text, fromQueue = false) {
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
    const realId = await api.sendRun(currentGroupId.value, sid, text, modelFor(sid))
    if (realId && realId !== sid) rekey(sid, realId)
    await refreshSessions()
    return true
  } catch (e) {
    st.running = false
    st.error = String(e?.message || e)
    logFrontend('error', `sendRun 失败: ${st.error}`)
    if (st.error.includes('模型')) notify('请先到「配置中心 → 模型配置」添加模型并填写 API Key')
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

function enqueue(text) {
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
  list.push({ id: qid(), text })
  logFrontend('info', `入队：session=${sid} 长度${text.length} 队列=${list.length}`)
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
function finishTurn(sid) {
  const st = ensureStream(sid)
  // AGENT_END 与 stream_error 可能对同一轮各报一次结束，只认第一次
  if (!st.running) return
  st.running = false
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
  const ok = await sendTo(sid, next.text, true)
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

// ---------- 分组记录（读的是该分组对应的 AgentScope 工作空间目录） ----------
async function loadRecords() {
  loadingRecords.value = true
  try {
    records.value = await api.groupRecords(currentGroupId.value)
  } catch (e) {
    notify(String(e?.message || e))
  } finally {
    loadingRecords.value = false
  }
}

function toggleRecords() {
  showRecords.value = !showRecords.value
  if (showRecords.value && !records.value) loadRecords()
}

onMounted(async () => {
  try {
    // 模型列表先加载：会话的模型选择依赖它才知道默认是哪个
    await loadModels()
    // 进门先进默认分组：未指定分组的对话都记在它下面（后端建 default 文件夹）
    currentGroupId.value = DEFAULT_GROUP_ID
    await refreshGroups()
    if (!sessions.value.length) await newSession()
    else currentId.value = sessions.value[0].sessionId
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
      if (t) {
        t.status = 'done'
        // 文件类工具跑完 => 后端已经把「涉及的文件」记下来了（交付工具则已落盘完成），
        // 拉一次列表把卡片显示出来。数据以列表接口为准，不解析事件里的文本。
        if (FILE_TOOLS.has(t.name)) refreshFiles(p.sessionId)
      }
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
      // 收尾再拉一次：最后一步交付可能没走到 TOOL_RESULT_END（例如被停止）
      refreshFiles(p.sessionId)
      refreshSessions()
      if (showRecords.value) loadRecords()
      // 收尾 + 重载权威历史 + 放行队列，顺序与原因见 finishTurn
      finishTurn(p.sessionId)
    }),
    onEvent('agent:CUSTOM', (p) => {
      // 只有流故障兜底帧用 CUSTOM(stream_error)，其余自定义事件忽略
      if (!p.sessionId || p.source || p.name !== 'stream_error') return
      flushDelta(p.sessionId)
      const st = ensureStream(p.sessionId)
      st.error = p.value?.message || '调用失败'
      logFrontend('error', `生成失败: ${st.error}`)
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
  offs.forEach((off) => typeof off === 'function' && off())
  clearTimeout(toastTimer)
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
      <div class="side-head">
        <span class="side-title">任务</span>
      </div>

      <!-- 唯一的一级入口：新建任务（未指定分组 → default） -->
      <button class="primary new-task" @click="newSession(DEFAULT_GROUP_ID)">＋ 新建任务</button>

      <!-- 分组树：分组 → 该组的一组对话；点对话看完整记录 -->
      <div class="group-tree">
        <div v-for="g in groups" :key="g.id" class="group">
          <div class="group-head" @click="toggleGroup(g.id)">
            <span class="caret">{{ expanded[g.id] ? '▾' : '▸' }}</span>
            <span class="group-name">{{ g.name }}</span>
            <span v-if="g.id === DEFAULT_GROUP_ID" class="group-badge">默认</span>
            <button
              class="group-add ghost"
              title="在此分组新建任务"
              @click.stop="newSession(g.id)"
            >＋</button>
          </div>
          <div v-if="expanded[g.id]" class="session-list">
            <div
              v-for="s in g.sessions"
              :key="s.sessionId"
              class="session-item"
              :class="{ active: s.sessionId === currentId && g.id === currentGroupId }"
              @click="currentGroupId = g.id; syncSessions(); openSession(s.sessionId)"
            >
              <span class="title">{{ s.title || '新会话' }}</span>
              <span v-if="streams[s.sessionId]?.running" class="dot" title="生成中"></span>
              <button class="del ghost" title="删除" @click.stop="removeSessionFrom(g, s.sessionId)">×</button>
            </div>
            <div v-if="!g.sessions?.length" class="empty-tip">暂无对话</div>
          </div>
        </div>
      </div>
    </aside>

    <main class="main">
      <header class="topbar">
        <div class="topbar-title">{{ currentSession?.title || '新任务' }}</div>
        <div class="topbar-meta">
          <span class="ws-tag">{{ groups.find((g) => g.id === currentGroupId)?.name || '默认分组' }}</span>
          <div class="menu-wrap">
            <button class="ghost menu-btn" title="更多" @click="showMenu = !showMenu">⋯</button>
            <div v-if="showMenu" class="menu-pop" @click="showMenu = false">
              <button class="ghost full" :class="{ on: showRecords }" @click="toggleRecords">📒 分组记录</button>
              <button class="ghost full" @click="openGroupDir">📂 打开分组目录</button>
              <button class="ghost full" @click="emit('config')">⚙ 配置中心</button>
              <button class="ghost full" @click="api.openLogDir()">📄 打开日志</button>
              <button class="ghost full" @click="emit('logout')">退出登录</button>
            </div>
          </div>
        </div>
      </header>

      <div class="body-row">
        <div class="chat-col">
          <div v-if="currentStream?.running" class="status running">
            <span class="spinner"></span> 正在生成…
          </div>
          <div v-else-if="currentStream?.error" class="status error">
            <span>⚠ {{ currentStream.error }}</span>
            <button class="ghost link" @click="api.openLogDir()">查看日志</button>
          </div>

          <ChatPanel
            :group-id="currentGroupId"
            :session-id="currentId"
            :stream="currentStream"
            :stopping="stopping"
            :models="models"
            :model-id="currentModelId"
            :preview-file-id="previewFile?.id || ''"
            :queue="currentQueue"
            :queue-sent="queueSent"
            :queue-paused="!!paused[currentId]"
            @send="send"
            @stop="stop"
            @pick-model="pickModel"
            @notify="notify"
            @preview="openPreview"
            @enqueue="enqueue"
            @queue-top="queueTop"
            @queue-edit="queueEdit"
            @queue-remove="queueRemove"
            @queue-reorder="queueReorder"
            @queue-resume="resumeQueue"
            @reloaded="onHistoryReloaded"
          />
        </div>

        <!-- 右侧预览：并排的独立一列（不是浮层），滑出时聊天区让位，不遮任何东西 -->
        <FilePreviewDrawer :file="previewFile" @close="previewFile = null" @notify="notify" />
      </div>
    </main>

    <aside v-if="showRecords" class="records">
      <header class="records-head">
        <span>分组记录</span>
        <button class="ghost" @click="showRecords = false">×</button>
      </header>
      <div v-if="loadingRecords" class="records-loading">加载中…</div>
      <div v-else-if="!records" class="records-loading">暂无内容</div>
      <div v-else class="records-body">
        <p class="records-path">{{ records.root }}</p>

        <section class="records-sec">
          <h4>MEMORY.md <span class="tag">分组长期记忆</span></h4>
          <pre>{{ records.memory || '（还没有积累长期记忆）' }}</pre>
        </section>

        <section class="records-sec">
          <h4>AGENTS.md <span class="tag">项目约定</span></h4>
          <pre>{{ records.agents || '（无）' }}</pre>
        </section>

        <section class="records-sec">
          <h4>每日记录 <span class="tag">memory/</span></h4>
          <template v-if="records.daily && records.daily.length">
            <details v-for="d in records.daily" :key="d.date" class="daily">
              <summary>{{ d.date }}</summary>
              <pre>{{ d.content }}</pre>
            </details>
          </template>
          <p v-else class="records-empty">（暂无按日记录）</p>
        </section>
      </div>
    </aside>

    <transition name="fade">
      <div v-if="toast" class="toast">{{ toast }}</div>
    </transition>
  </div>
</template>

<style scoped>
.app {
  display: flex;
  height: 100%;
}

.sidebar {
  width: 240px;
  flex: 0 0 240px;
  display: flex;
  flex-direction: column;
  background: var(--panel);
  border-right: 1px solid var(--border);
  padding: 14px 12px;
  gap: 12px;
}

.side-head {
  display: flex;
  align-items: center;
  padding: 2px 4px 0;
}

.side-title {
  font-size: 15px;
  font-weight: 600;
  color: var(--text);
}

.new-task {
  width: 100%;
}

/* 分组树占满侧栏剩余高度，内部滚动 */
.group-tree {
  flex: 1;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 10px;
  margin-top: 2px;
}

.group-head {
  display: flex;
  align-items: center;
  gap: 4px;
  padding: 4px 6px;
  cursor: pointer;
  color: var(--text-2);
  border-radius: 6px;
}

.group-head:hover {
  background: var(--panel-2);
}

.group-head .caret {
  font-size: 11px;
  width: 12px;
  color: var(--text-3);
}

.group-name {
  flex: 1;
  font-size: 12px;
  font-weight: 600;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.group-badge {
  font-size: 10px;
  color: var(--primary);
  background: var(--primary-soft);
  border-radius: 4px;
  padding: 1px 4px;
}

.group-add {
  padding: 0 5px;
  font-size: 15px;
  line-height: 1;
  opacity: 0.5;
}

.group-head:hover .group-add {
  opacity: 1;
}

.group .session-list {
  margin-left: 10px;
  border-left: 1px solid var(--border);
  padding-left: 4px;
}

.session-list {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.session-item {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 8px 8px 8px 10px;
  border-radius: 8px;
  cursor: pointer;
  color: var(--text-2);
}

.session-item:hover {
  background: var(--panel-2);
}

.session-item.active {
  background: var(--primary-soft);
  color: var(--primary);
  font-weight: 600;
}

.session-item .title {
  flex: 1;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 13px;
}

.session-item .del {
  opacity: 0;
  padding: 0 6px;
  font-size: 16px;
  line-height: 1;
}

.session-item:hover .del {
  opacity: 1;
}

.dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--primary);
  animation: pulse 1.1s infinite ease-in-out;
}

@keyframes pulse {
  0%,
  100% {
    opacity: 0.25;
  }
  50% {
    opacity: 1;
  }
}

.empty-tip {
  color: var(--text-3);
  font-size: 12px;
  text-align: center;
  padding: 20px 0;
}

.sidebar-foot {
  border-top: 1px solid var(--border);
  padding-top: 10px;
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.full {
  width: 100%;
  text-align: left;
}

.full.on {
  color: var(--primary);
  background: rgba(47, 107, 255, 0.08);
}

.main {
  flex: 1;
  display: flex;
  flex-direction: column;
  min-width: 0;
}

/* 聊天区 + 右侧预览并排。预览是独立一列而不是浮层：滑出时聊天区让位，不遮挡内容 */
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

.topbar {
  height: 52px;
  flex: 0 0 52px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 0 20px;
  background: var(--panel);
  border-bottom: 1px solid var(--border);
}

.topbar-title {
  font-size: 14px;
  font-weight: 600;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.topbar-meta {
  display: flex;
  align-items: center;
  gap: 10px;
}

.ws-tag {
  font-size: 12px;
  color: var(--text-2);
  background: var(--panel-2);
  border: 1px solid var(--border);
  border-radius: 999px;
  padding: 3px 10px;
}

.menu-wrap {
  position: relative;
}

.menu-btn {
  font-size: 20px;
  line-height: 1;
  padding: 4px 10px;
}

.menu-pop {
  position: absolute;
  top: 34px;
  right: 0;
  z-index: 30;
  width: 180px;
  display: flex;
  flex-direction: column;
  gap: 2px;
  padding: 6px;
  background: var(--panel);
  border: 1px solid var(--border);
  border-radius: 10px;
  box-shadow: var(--shadow);
}

.status {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 8px 20px;
  font-size: 12.5px;
}

.status.running {
  color: var(--text-2);
  background: #f2f6ff;
  border-bottom: 1px solid #e2ebff;
}

.status.error {
  color: var(--danger);
  background: #fef1f1;
  border-bottom: 1px solid #f8dcdc;
  justify-content: space-between;
}

.status.error .link {
  color: var(--danger);
  text-decoration: underline;
  font-size: 12.5px;
}

.spinner {
  width: 10px;
  height: 10px;
  border-radius: 50%;
  border: 2px solid #c8d8ff;
  border-top-color: var(--primary);
  animation: spin 0.8s linear infinite;
}

@keyframes spin {
  to {
    transform: rotate(360deg);
  }
}

.records {
  width: 380px;
  flex: 0 0 380px;
  background: var(--panel);
  border-left: 1px solid var(--border);
  display: flex;
  flex-direction: column;
}

.records-head {
  height: 52px;
  flex: 0 0 52px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 0 16px;
  border-bottom: 1px solid var(--border);
  font-weight: 600;
  font-size: 13.5px;
}

.records-loading,
.records-empty {
  padding: 20px;
  font-size: 12.5px;
  color: var(--text-3);
}

.records-body {
  flex: 1;
  overflow-y: auto;
  padding: 14px 16px 24px;
}

.records-path {
  font-size: 11px;
  color: var(--text-3);
  word-break: break-all;
  margin: 0 0 14px;
}

.records-sec {
  margin-bottom: 18px;
}

.records-sec h4 {
  margin: 0 0 8px;
  font-size: 12.5px;
  font-weight: 600;
  display: flex;
  align-items: center;
  gap: 6px;
}

.tag {
  font-size: 10.5px;
  font-weight: 400;
  color: var(--text-3);
  background: var(--panel-2);
  border: 1px solid var(--border);
  border-radius: 4px;
  padding: 1px 5px;
}

.records-sec pre {
  margin: 0;
  font-size: 11.5px;
  line-height: 1.65;
  color: var(--text-2);
  background: var(--panel-2);
  border: 1px solid var(--border);
  border-radius: 8px;
  padding: 10px;
  white-space: pre-wrap;
  word-break: break-word;
  max-height: 320px;
  overflow-y: auto;
  font-family: Consolas, monospace;
}

.daily {
  margin-bottom: 6px;
}

.daily summary {
  cursor: pointer;
  font-size: 12px;
  color: var(--text-2);
  padding: 4px 0;
}

.toast {
  position: fixed;
  left: 50%;
  bottom: 28px;
  transform: translateX(-50%);
  background: rgba(31, 35, 41, 0.9);
  color: #fff;
  font-size: 13px;
  padding: 9px 16px;
  border-radius: 8px;
}

.fade-enter-active,
.fade-leave-active {
  transition: opacity 0.2s;
}

.fade-enter-from,
.fade-leave-to {
  opacity: 0;
}
</style>
