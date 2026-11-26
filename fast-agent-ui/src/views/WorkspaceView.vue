<script setup>
import { computed, onMounted, onUnmounted, reactive, ref } from 'vue'
import { api, logFrontend, onEvent } from '../api/bridge'
import { confirmDialog } from '../utils/confirm'
import ChatPanel from '../components/ChatPanel.vue'
import FilePreviewDrawer from '../components/FilePreviewDrawer.vue'
import InterruptDialog from '../components/InterruptDialog.vue'

const props = defineProps({
  workspace: { type: Object, required: true }
})
const emit = defineEmits(['back', 'logout', 'config'])

const sessions = ref([])
const currentId = ref('')
const streams = reactive({}) // sessionId -> { content, reasoning, running, error, seq }
const stopping = ref(false)
const toast = ref('')
/** 可选的模型列表（来自模型配置） */
const models = ref([])

const showRecords = ref(false)
const records = ref(null)
const loadingRecords = ref(false)
/** 右侧预览中的文件（来自卡片点击）；null = 收起 */
const previewFile = ref(null)

/**
 * 待处理的「人机交互中断」，按会话存：`sessionId -> { list, answers }`。
 *
 * <p>中断来自 AgentScope 原生事件 `REQUIRE_USER_CONFIRM`（后端按工具调用拆成一条一条，
 * 并缓存等前端 resume）。语义上这一轮**没有结束**（模型在等你的答复），
 * 所以 `st.running = false` 的同时表单必须一直挂着，直到用户答复完并把 resume 发回去。
 *
 * <p>为什么要排队：一条 REQUIRE_USER_CONFIRM 可能带**多个**待确认工具调用
 * （模型同一步里调了两个 write_file 就是两条），核心层恢复时要求这些
 * 中断在**同一次** resume 里一起答复（见 ReActAgent$CallExecution.validateAndAcceptConfirmResults：
 * 一条答复只能对应一个待确认调用，重复或对不上都会抛 IllegalStateException）。
 * 所以这里逐条问、答完凑成一批再提交。
 *
 * <p>按会话存而不是单个变量：表单没处理就切走去看别的会话，回来还得能看到。
 */
const interrupts = reactive({})

/** 当前待回答的那一条（list 里第一条没答过的） */
const pendingInterrupt = computed(() => {
  const box = interrupts[currentId.value]
  if (!box || !box.list.length) return null
  const idx = box.list.findIndex((it) => !box.answers.has(it.id))
  return box.list[idx < 0 ? box.list.length - 1 : idx]
})

/** 进度提示用：当前第几条 / 共几条 */
const interruptStep = computed(() => {
  const box = interrupts[currentId.value]
  if (!box) return { index: 1, total: 1 }
  const idx = box.list.findIndex((it) => !box.answers.has(it.id))
  return { index: (idx < 0 ? box.list.length - 1 : idx) + 1, total: box.list.length }
})

/** resume 请求在途：按钮禁用，避免连点发出两次答复 */
const interruptBusy = ref(false)

/**
 * 待发送队列：`sessionId -> [{ id, text }]`。
 *
 * <p>生成中提交的消息排在这里，等**这一轮真的结束**（不在生成、也没有停在等用户答复）
 * 再由 {@link pumpQueue} 依次发出。队列放在这一层而不是 ChatPanel：出队要跟着 run 的
 * 生命周期走，而 run 状态（streams / interrupts / 轮询）都在这里。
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

/** 记下（或补齐）某会话的中断；同一个中断 id 不重复入队 */
function setInterrupts(sid, list) {
  const incoming = (list || []).filter((it) => it && it.id)
  if (!incoming.length) return
  const box = interrupts[sid] || (interrupts[sid] = { list: [], answers: new Map() })
  const known = new Set(box.list.map((it) => it.id))
  incoming.forEach((it) => {
    if (!known.has(it.id)) {
      box.list.push(it)
      known.add(it.id)
    }
  })
}

let offs = []
let pollTimer = null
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
    const info = await api.setSessionModel(props.workspace.id, sid, id)
    const s = sessions.value.find((x) => x.sessionId === sid)
    if (s) s.modelId = info.modelId
    notify('已切换模型，这个会话下次进入仍用它')
  } catch (e) {
    notify(String(e?.message || e))
  }
}

/**
 * 切换该会话的「允许完全访问」。
 *
 * <p>开启后：所有工具不再弹授权确认，且模型不能再向你提问（后端会把 ask_user 工具摘掉）。
 * 和模型一样记在会话索引上，下次进入这个会话自动恢复。
 */
async function toggleFullAccess(on) {
  const sid = currentId.value
  if (!sid) return
  try {
    const info = await api.setSessionFullAccess(props.workspace.id, sid, on)
    const s = sessions.value.find((x) => x.sessionId === sid)
    if (s) s.fullAccess = info.fullAccess
    notify(
      on
        ? '已开启完全访问：工具不再弹确认，模型也不能再向你提问'
        : '已关闭完全访问：工具授权确认恢复'
    )
  } catch (e) {
    notify(String(e?.message || e))
  }
}

function notify(msg) {
  toast.value = msg
  clearTimeout(toastTimer)
  toastTimer = setTimeout(() => (toast.value = ''), 3000)
}

/** 打开该工作空间的数据目录（<用户目录>/.workspace） */
async function openWorkspaceDir() {
  try {
    await api.openWorkspaceDir(props.workspace.id)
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
    const list = (await api.listFiles(props.workspace.id, sessionId)) || []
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

/**
 * 用服务端的快照补上本地的流式正文 / 思考。
 *
 * <p>缓冲区里对应的那截必须同时清掉：快照是服务端按同一串 delta 拼的，只会比我们全，
 * 那些字已经包含在里面了，留着会被下一次 flush 再叠一遍（正文就会多出几个重复的字）。
 * 工具参数的缓冲不动 —— 快照不带参数，清了就只剩半截参数可看。
 *
 * @param {'content'|'reasoning'} field 补的是正文还是思考
 */
function adoptSnapshot(sid, field, text) {
  const b = deltaBuf.get(sid)
  if (b) b[field] = ''
  ensureStream(sid)[field] = text
}

/** 丢弃某会话的未落库增量（删除会话 / 开始新一轮时调用，避免写入已作废的状态） */
function clearDelta(threadId) {
  const b = deltaBuf.get(threadId)
  if (!b) return
  if (b.timer) clearTimeout(b.timer)
  deltaBuf.delete(threadId)
}

// ---------- 轮询兜底 ----------
function stopPolling() {
  if (pollTimer) {
    clearInterval(pollTimer)
    pollTimer = null
  }
}

function startPolling(sessionId) {
  stopPolling()
  // 2 秒一次：这只是原生事件通道失效时的兜底。原来 250ms 会在整轮生成期间
  // 持续拉取整段回答（每秒 4 次 × 几十 KB），白白占带宽和主线程。
  pollTimer = setInterval(async () => {
    try {
      const snap = await api.getStreamSnapshot(props.workspace.id, sessionId)
      const st = streams[sessionId]
      if (!st) return
      // 快照补齐（事件通道失效时的兜底）。两个前提缺一不可：
      //  ① 快照是**接着**我们已经收到的正文往下写的（不接续说明服务端还留着上一轮的
      //     正文、而这一轮才刚起步，认了就会把上一轮的回答顶到这一轮的头上）；
      //  ② 补进来之后要把缓冲里那截丢掉 —— 那些字已经包在快照里了，
      //     不丢的话下一次 flush 会把它们再落一遍。
      // 实测就是这里把正文落成了 1019 字（落库 1014 字），多出的 5 个字来自当时还没
      // flush 的缓冲；而正文一差几个字就再也对不上落库版本，界面上变成两条一样的回答。
      // 漏得最狠的情况（整轮都没收到通道事件、正文一直是空的）这里补不上，
      // 但那一轮结束时重载权威历史会把正文补齐，只是生成期间看不到进度。
      if (snap.content && st.content && snap.content.length > st.content.length
          && snap.content.startsWith(st.content)) {
        adoptSnapshot(sessionId, 'content', snap.content)
      }
      if (snap.reasoning && st.reasoning && snap.reasoning.length > st.reasoning.length
          && snap.reasoning.startsWith(st.reasoning)) {
        adoptSnapshot(sessionId, 'reasoning', snap.reasoning)
      }
      if (snap.error && !st.error) st.error = snap.error
      // 事件通道失效时靠快照补齐耗时与 token（后端两处都存了）
      if (snap.durationMs) st.durationMs = snap.durationMs
      if (snap.inputTokens) st.inputTokens = snap.inputTokens
      if (snap.outputTokens) st.outputTokens = snap.outputTokens
      if (snap.totalTokens) st.totalTokens = snap.totalTokens
      // 兜底路径也要认出「停在等答复」的中断：否则这里会把队列往下放，
      // 而那一轮其实还在等用户填表单
      if (snap.interrupts && snap.interrupts.length) setInterrupts(sessionId, snap.interrupts)
      if (!snap.running) {
        stopPolling()
        // 只在「真的从生成中落到结束」这一跳上收尾并出队：快照可能有一瞬间还没反映
        // 刚发起的那一轮，那种情况下出队会把正在跑的这轮打断（后端会 interrupt 掉它）。
        // wasRunning 的判断已收进 finishTurn（它自己认「本轮是否在跑」）。
        finishTurn(sessionId, { pump: !interrupts[sessionId] })
      }
    } catch (e) {
      logFrontend('warn', `轮询快照失败: ${e?.message || e}`)
    }
  }, 2000)
}

// ---------- 会话 ----------
async function refreshSessions() {
  sessions.value = (await api.listSessions(props.workspace.id)) || []
}

async function openSession(sid) {
  if (sid === currentId.value) return
  // 预览窗口是会话内的东西，换会话就收起来，免得看着上一个会话的文件
  previewFile.value = null
  currentId.value = sid
  // 上一轮停在「等用户确认」的会话，切回来时把表单恢复出来
  await restoreInterrupts(sid)
  // 队列是按会话存的：切回来时如果有攒着的消息（之前被中断卡住的），补一次出队尝试
  pumpQueue(sid)
}

async function newSession() {
  const s = await api.createSession(props.workspace.id)
  await refreshSessions()
  currentId.value = s.sessionId
}

async function removeSession(sid) {
  const ok = await confirmDialog('删除这个会话？对话记录会被清空。', {
    title: '删除会话',
    confirmText: '删除'
  })
  if (!ok) return
  await api.deleteSession(props.workspace.id, sid)
  // 该会话的未落库增量一并丢弃，否则定时器会把状态又建回来
  clearDelta(sid)
  delete streams[sid]
  delete interrupts[sid]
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
  // 上一轮还在等确认：这一轮还没结束，先处理输入框上方那张表单
  // （后端也会拒，这里提前拦一下省一次请求）
  if (interrupts[sid]) {
    notify('请先处理输入框上方的表单（工具授权或补充信息）')
    return false
  }
  const st = resetStream(sid)
  const isCurrent = sid === currentId.value
  if (isCurrent) {
    stopping.value = false
    stopPolling()
  }
  if (fromQueue) queueSent.value = { sid, text, at: Date.now() }

  logFrontend('info', `发送: ws=${props.workspace.id} session=${sid} 长度=${text.length}`)

  try {
    // 带上该会话的模型：切换后立即生效，同时后端会把它记到该会话上
    const realId = await api.sendRun(props.workspace.id, sid, text, modelFor(sid))
    if (realId && realId !== sid) rekey(sid, realId)
    if (currentId.value === (realId || sid)) startPolling(currentId.value)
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
 * 后端换了会话 id（新建会话时 threadId 会用新建的那个）时，把挂在旧 id 上的东西搬过去。
 * 漏搬一样就会出问题：状态搬了队列没搬 → 队列消失；队列搬了中断没搬 → 表单找不回。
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
  if (interrupts[from]) {
    interrupts[to] = interrupts[from]
    delete interrupts[from]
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
 * 本轮收尾的唯一入口：AGENT_END、CUSTOM(stream_error)、轮询兜底三条路都走这里。
 *
 * <p>三件事：把 `running` 落下来、必要时递增 `seq`（触发 ChatPanel 重载权威历史）、
 * 再放行队列。**顺序不能乱，也不能挤在同一个 tick 里** —— 立刻出队的话，下一轮一进
 * {@link sendTo} 就把 `running` 又置回 true 并递增 `seq`，而 ChatPanel 那条
 * 「seq 变化 → 重载」带 `!running` 守卫，于是这次重载整个被顶掉：
 * 上一轮的回答既不在流里（已被 resetStream 清空）、也不在重载后的历史里（压根没重载），
 * 界面上就整条消失，直到下一轮结束才突然冒出来。
 * 所以这里只登记「等重载完成」，由 {@link onHistoryReloaded} 回来放行。
 *
 * <p>停在「等用户答复」的那一轮语义上没结束：既不重载（重载会把正在长的那条回答
 * 换成落库的半截版本，resume 后又长出一条新的 —— 界面上就是两条重复回答），
 * 也不放行队列。
 *
 * @param {boolean} [opts.reload] 是否递增 seq 触发权威历史重载
 * @param {boolean} [opts.pump]   是否放行队列
 */
function finishTurn(sid, { reload = true, pump = true } = {}) {
  const st = ensureStream(sid)
  // 事件通道与轮询兜底可能对同一轮各报一次结束，只认第一次
  if (!st.running) return
  st.running = false
  if (reload) st.seq += 1
  if (!pump) return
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
 * <p>三个前置条件缺一不可 —— 不在生成中、没停在等用户答复、没有因「停止」而暂停。
 * 中断那种情况语义上「本轮未结束」，必须等用户答完（resume 后跑完再回到这里）。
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
  if (interrupts[sid]) return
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
    await api.stopStream(props.workspace.id, sid)
  } finally {
    // 中断时刻可能还有没落库的增量，收尾前先补齐
    flushDelta(sid)
    stopping.value = false
    stopPolling()
  }
}

// ---------- 人机交互：把用户的答复作为 resume 发回去 ----------

/**
 * 提交一条答复（工具授权：允许 / 拒绝；ask_user：表单）。
 *
 * 一次可能有多条中断，必须**全部答完再发一次** resume（见上面 interrupts 的注释），
 * 所以这里只入队；凑齐了才真正发请求。
 */
function submitInterrupt(answer) {
  const sid = currentId.value
  const box = interrupts[sid]
  if (!box || !answer?.interruptId) return
  box.answers.set(answer.interruptId, answer)
  if (box.list.some((it) => !box.answers.has(it.id))) return // 还有没答的：表单自动切下一条
  resumeSession(sid, box)
}

/**
 * 把这一批答复发回后端，接着上一轮继续跑。
 *
 * 这里**不能**走 send() 的 resetStream()：这一轮并没有结束，正文是接着上半截回答往下写的，
 * 清空会把已经生成的内容抹掉。
 */
async function resumeSession(sid, box) {
  const resume = box.list.map((it) => box.answers.get(it.id)).filter(Boolean)
  if (resume.length !== box.list.length) return
  const st = ensureStream(sid)
  interruptBusy.value = true
  st.error = ''
  st.running = true
  if (!st.startedAt) st.startedAt = Date.now()
  stopPolling()
  try {
    await api.sendRun(props.workspace.id, sid, '', currentModelId.value, resume)
    // 成功：AGENT_START 已置回 running，这一批中断作废
    delete interrupts[sid]
    startPolling(sid)
  } catch (e) {
    st.running = false
    st.error = String(e?.message || e)
    // 失败后以服务端为准重建：真没开始跑（中断还在），表单会被拉回来，用户可以改完再点一次；
    // 已经跑起来过（中断已作废）就保持关闭，别挡着用户发新消息。
    delete interrupts[sid]
    logFrontend('error', `resume 失败: ${st.error}`)
    notify(st.error)
    restoreInterrupts(sid)
  } finally {
    interruptBusy.value = false
  }
}

/** 刷新页面 / 切回老会话时把表单恢复出来（后端把中断存进了状态快照） */
async function restoreInterrupts(sid) {
  if (!sid || interrupts[sid]) return
  try {
    const snap = await api.getStreamSnapshot(props.workspace.id, sid)
    setInterrupts(sid, snap?.interrupts)
  } catch (e) {
    logFrontend('warn', `恢复中断表单失败: ${e?.message || e}`)
  }
}

// ---------- 工作空间级记录 ----------
async function loadRecords() {
  loadingRecords.value = true
  try {
    records.value = await api.workspaceRecords(props.workspace.id)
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
    await refreshSessions()
    if (!sessions.value.length) await newSession()
    else currentId.value = sessions.value[0].sessionId
    // 上次退出时可能正卡在「等你确认」的那一轮，进来先把表单恢复出来
    await restoreInterrupts(currentId.value)
    // 队列是内存里的（刷新即空），这里兜一下「刚切进工作空间就出队」的路径
    pumpQueue(currentId.value)
  } catch (e) {
    logFrontend('error', `加载会话失败: ${e?.message || e}`)
  }

  // AgentScope 原生事件流：事件名就是 AgentEventType（见 api/bridge.js 的 sendRun）。
  // sessionId 是后端补的传输字段，用来区分同时跑的多个会话。
  offs = [
    onEvent('agent:AGENT_START', (p) => {
      // 子 agent 也会转发自己的生命周期事件（source 非空），不能让它清掉父轮的中断
      if (!p.sessionId || p.source) return
      const st = ensureStream(p.sessionId)
      st.running = true
      st.error = ''
      // 新一轮已经开始，上一批中断已经被答复（resume）或作废
      delete interrupts[p.sessionId]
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
      // 原生事件自带单次调用的 ChatUsage，快照取的是同一份最新累计值
      if (p.usage.inputTokens != null) st.inputTokens = p.usage.inputTokens
      if (p.usage.outputTokens != null) st.outputTokens = p.usage.outputTokens
      if (p.usage.totalTokens != null) st.totalTokens = p.usage.totalTokens
    }),
    onEvent('agent:REQUIRE_USER_CONFIRM', (p) => {
      if (!p.sessionId || p.source) return
      flushDelta(p.sessionId)
      // 一条事件可能带多个待确认工具调用：拆成一条一个表单，id 用 toolCallId
      // （后端恢复时正是按这个 id 找原始 ToolUseBlock 构造 ConfirmResult）
      const ints = (p.toolCalls || [])
        .filter((tc) => tc && tc.id)
        .map((tc) => ({ ...p, id: tc.id, toolCalls: [tc] }))
      if (!ints.length) return
      setInterrupts(p.sessionId, ints)
      const asking = new Set(ints.map((it) => it.id))
      ensureStream(p.sessionId).tools.forEach((t) => {
        if (asking.has(t.id) && t.status !== 'done') t.status = 'awaiting'
      })
      logFrontend('info', `本轮等待用户处理：中断 ${ints.length} 项`)
    }),
    onEvent('agent:AGENT_END', (p) => {
      if (!p.sessionId || p.source) return
      // 先落库：最后几个 token 可能还躺在缓冲里，不 flush 会少字
      flushDelta(p.sessionId)
      const st = ensureStream(p.sessionId)
      // 停在等用户答复时语义上这一轮**没结束**：不重载、不放行队列
      const waiting = !!(interrupts[p.sessionId]?.list?.length)
      const asking = new Set((interrupts[p.sessionId]?.list || []).map((it) => it.id))
      st.tools.forEach((t) => {
        if (t.status !== 'done' && !asking.has(t.id)) t.status = 'done'
      })
      if (st.startedAt) st.durationMs = Date.now() - st.startedAt
      // 收尾再拉一次：最后一步交付可能没走到 TOOL_RESULT_END（例如被中断）
      refreshFiles(p.sessionId)
      refreshSessions()
      if (showRecords.value) loadRecords()
      // 收尾 + 重载权威历史 + 放行队列，顺序与原因见 finishTurn
      finishTurn(p.sessionId, { reload: !waiting, pump: !waiting })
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
  // 这批订阅就会永久留在事件总线上（下次再进工作空间又多一套，事件被重复消费）。
  // 这里补一次退订。
  if (unmounted) {
    offs.forEach((off) => typeof off === 'function' && off())
    offs = []
  }
})

onUnmounted(() => {
  unmounted = true
  offs.forEach((off) => typeof off === 'function' && off())
  stopPolling()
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
      <div class="ws-brand">
        <button class="ghost back" title="返回工作空间列表" @click="emit('back')">‹</button>
        <span class="ws-brand-name">{{ workspace.name }}</span>
      </div>

      <button class="primary new-session" @click="newSession">＋ 新建会话</button>

      <div class="session-list">
        <div
          v-for="s in sessions"
          :key="s.sessionId"
          class="session-item"
          :class="{ active: s.sessionId === currentId }"
          @click="openSession(s.sessionId)"
        >
          <span class="title">{{ s.title || '新会话' }}</span>
          <span v-if="streams[s.sessionId]?.running" class="dot" title="生成中"></span>
          <button class="del ghost" title="删除" @click.stop="removeSession(s.sessionId)">×</button>
        </div>
        <div v-if="!sessions.length" class="empty-tip">暂无会话</div>
      </div>

      <div class="sidebar-foot">
        <button class="ghost full" :class="{ on: showRecords }" @click="toggleRecords">
          📒 工作空间记录
        </button>
        <button class="ghost full" @click="openWorkspaceDir">📂 打开工作目录</button>
        <button class="ghost full" @click="emit('config')">⚙ 配置中心</button>
        <button class="ghost full" @click="api.openLogDir()">📄 打开日志</button>
        <button class="ghost full" @click="emit('logout')">退出登录</button>
      </div>
    </aside>

    <main class="main">
      <header class="topbar">
        <div class="topbar-title">{{ currentSession?.title || '新会话' }}</div>
        <div class="topbar-meta">
          <span class="ws-tag">{{ workspace.name }}</span>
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
            :workspace-id="workspace.id"
            :session-id="currentId"
            :stream="currentStream"
            :stopping="stopping"
            :models="models"
            :model-id="currentModelId"
            :full-access="!!currentSession?.fullAccess"
            :preview-file-id="previewFile?.id || ''"
            :queue="currentQueue"
            :queue-sent="queueSent"
            :queue-paused="!!paused[currentId]"
            @send="send"
            @stop="stop"
            @pick-model="pickModel"
            @toggle-full-access="toggleFullAccess"
            @notify="notify"
            @preview="openPreview"
            @enqueue="enqueue"
            @queue-top="queueTop"
            @queue-edit="queueEdit"
            @queue-remove="queueRemove"
            @queue-reorder="queueReorder"
            @queue-resume="resumeQueue"
            @reloaded="onHistoryReloaded"
          >
            <!-- 人机交互表单：贴在输入框上方，不遮挡消息区。答复没提交完，
                 这一轮就没有结束，所以卡片会一直挂到用户处理完。 -->
            <template #interrupt>
              <InterruptDialog
                v-if="pendingInterrupt"
                :interrupt="pendingInterrupt"
                :busy="interruptBusy"
                :step="interruptStep.index"
                :total="interruptStep.total"
                @submit="submitInterrupt"
              />
            </template>
          </ChatPanel>
        </div>

        <!-- 右侧预览：并排的独立一列（不是浮层），滑出时聊天区让位，不遮任何东西 -->
        <FilePreviewDrawer :file="previewFile" @close="previewFile = null" @notify="notify" />
      </div>
    </main>

    <aside v-if="showRecords" class="records">
      <header class="records-head">
        <span>工作空间记录</span>
        <button class="ghost" @click="showRecords = false">×</button>
      </header>
      <div v-if="loadingRecords" class="records-loading">加载中…</div>
      <div v-else-if="!records" class="records-loading">暂无内容</div>
      <div v-else class="records-body">
        <p class="records-path">{{ records.root }}</p>

        <section class="records-sec">
          <h4>MEMORY.md <span class="tag">工作空间级记忆</span></h4>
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

.ws-brand {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 2px 0 6px;
}

.back {
  font-size: 20px;
  line-height: 1;
  padding: 0 8px;
}

.ws-brand-name {
  font-size: 15px;
  font-weight: 600;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.new-session {
  width: 100%;
}

.session-list {
  flex: 1;
  overflow-y: auto;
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

.ws-tag {
  font-size: 12px;
  color: var(--text-2);
  background: var(--panel-2);
  border: 1px solid var(--border);
  border-radius: 999px;
  padding: 3px 10px;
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
