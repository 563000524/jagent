<script setup>
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { api, logFrontend } from '../api/bridge'
import MarkdownBlock from './MarkdownBlock.vue'
import FileCard from './FileCard.vue'
import WidgetBlock from './WidgetBlock.vue'
import BrandMark from './BrandMark.vue'
import QueueList from './QueueList.vue'
import ConfirmDialog from './ConfirmDialog.vue'

const props = defineProps({
  groupId: { type: String, default: '' },
  sessionId: { type: String, default: '' },
  stream: { type: Object, default: null },
  stopping: { type: Boolean, default: false },
  /** 可选模型列表（来自模型配置：配置文件里的预设 + 用户自定义） */
  models: { type: Array, default: () => [] },
  /** 当前会话生效的模型 id */
  modelId: { type: String, default: '' },
  /** 右侧正在预览的文件路径，用于高亮对应的卡片 */
  previewPath: { type: String, default: '' },
  /** 待发送队列（生成中提交的消息排在这里，由外层在当前轮结束后依次发出） */
  queue: { type: Array, default: () => [] },
  /** 外层刚从队列里自动发出的一条：`{ sid, text, at }`，用来补一条本地用户气泡 */
  queueSent: { type: Object, default: null },
  /** 队列被「停止」打断后暂停自动出队，等用户点「继续发送」 */
  queuePaused: { type: Boolean, default: false },
  /** 当前模型的账户余额 `{ ok, available, currency, total, granted, toppedUp, message }`，null 表示还没查 */
  balance: { type: Object, default: null },
  /** 当前待确认请求：非空时替换输入框原地显示表单（WorkBuddy 同款） */
  activeConfirm: { type: Object, default: null },
  /** 当前打开表单的 replyId：用于确认按钮的 toggle 高亮/文案 */
  activeReplyId: { type: String, default: '' }
})
const emit = defineEmits([
  'send',
  'stop',
  'pick-model',
  'notify',
  'preview',
  'enqueue',
  'queue-top',
  'queue-edit',
  'queue-remove',
  'queue-reorder',
  'queue-resume',
  /** 点余额数字：外层重新查一次 */
  'refresh-balance',
  /** 权威历史重载完成（带 sessionId）：外层排队中的下一条要等这一跳 */
  'reloaded',
  /** 点历史消息上的「等待确认」按钮：外层打开确认表单 */
  'confirm',
  /** 确认表单提交完成 / 关闭 */
  'confirm-done',
  'confirm-close'
])

const messages = ref([])
const pending = ref([])
const input = ref('')

/**
 * 各会话的附件草稿：`sessionId -> [{file, name, size, type}]`。
 * 与文字草稿一样按会话隔离（ChatPanel 常驻，切会话不销毁）。
 */
const attachments = ref([])
const attachmentsBySession = {}
/**
 * 各会话的输入草稿：`sessionId -> 文字`。
 *
 * <p>ChatPanel 是常驻组件（切会话不销毁），只有一个 input，切走时把用户打的半截话
 * 收进这里、切回来再还原 —— 否则 A 会话的草稿会跟着跑到 B 会话的输入框里。
 * 只在内存里，刷新页面即丢（不做跨设备持久化）。
 */
const drafts = {}
const scroller = ref(null)
const box = ref(null)

// ---------- 历史分页 ----------
//
// 打开会话只恢复最新 PAGE 轮，往上滚再取更早的一页 —— 顺序与游标都由后端
// sessions.json 里登记的 threadId 决定，前端只记「当前最早的那一轮」。

const PAGE = 10
/** 还能不能再往上加载 */
const hasMore = ref(false)
/** 正在取更早的一页（防重复触发） */
const loadingOlder = ref(false)
/** 下一页游标：当前已加载的最早一轮的 threadId */
let oldestBefore = ''
/** 当前已加载的轮数（整页重载时按它取，别把用户翻出来的历史又缩回 10 轮） */
let loadedTurns = 0

// ---------- 模型下拉 ----------
//
// 分组切换/新建只在左侧栏做，输入框这里只留「这一轮用哪个模型」。

/** 币种符号：DeepSeek 国内账号是 CNY，美元账号是 USD */
const balanceSymbol = computed(() => (props.balance?.currency === 'USD' ? '$' : '¥'))
/** 余额只显示总余额，明细放 title —— 这里空间很窄，多一个数字就挤到发送按钮 */
const balanceText = computed(() => {
  const b = props.balance
  return b?.ok ? `${balanceSymbol.value}${b.total}` : ''
})
/** 悬停提示：明细 + 失败原因 + 「点击刷新」 */
const balanceTitle = computed(() => {
  const b = props.balance
  if (!b) return '正在查询余额…'
  if (!b.ok) return `${b.message || '余额不可用'}\n点击重试`
  const s = balanceSymbol.value
  return [
    `总余额 ${s}${b.total}`,
    `赠送 ${s}${b.granted}`,
    `充值 ${s}${b.toppedUp}`,
    b.available ? '' : '余额不足，调用会被服务商拒绝',
    '点击刷新'
  ].filter(Boolean).join('\n')
})

// ---------- 滚动跟随 ----------
//
// 这一段必须声明在下面的 watch 之前：会话切换那个 watch 是 immediate 的，
// 回调在 setup 期间同步执行，晚于它声明的 const 会踩暂时性死区（TDZ 报错）。

/** 跨环境取 rAF：JavaFX WebView 的 WebKit 支持，兜底用定时器 */
const raf = typeof requestAnimationFrame === 'function'
  ? requestAnimationFrame
  : (fn) => setTimeout(fn, 16)

let scrollScheduled = false

/** 距底部多少像素以内仍算「停在底部」 */
const STICK_PX = 48

/**
 * 是否跟随流式内容自动滚到底。
 *
 * <p>生成期间每十几毫秒就有一批增量，若**无条件**把 scrollTop 拨到底，用户正在做的
 * 滚轮 / 拖动条动作会立刻被抹掉 —— 表现就是「生成回答时页面滚不动」。
 * 所以只有本来就在底部时才跟随；用户往上翻看历史就安静下来，
 * 等他自己滚回底部、或主动发消息 / 切会话再恢复。
 */
const stickBottom = ref(true)

/** 上一次由本组件拨到的滚动位置：用来把「自己滚的」与「用户滚的」区分开 */
let selfTop = -1

function onScroll() {
  const el = scroller.value
  if (!el) return
  // 滚到顶部附近就取更早的一页（不等到 0，手感更顺）
  if (el.scrollTop < 80) loadOlder()
  // scroll 事件是异步派发的，标志位配不准；比位置最可靠
  if (Math.abs(el.scrollTop - selfTop) <= 1) return
  stickBottom.value = el.scrollHeight - el.scrollTop - el.clientHeight <= STICK_PX
}

/**
 * 往上滚到顶：取更早的一页，并把视觉位置钉在原来那条消息上。
 *
 * <p>直接 prepend 会让内容在顶部变长、用户眼前的内容整体往下跳，
 * 所以要按「新增的高度」把 scrollTop 补回去。
 */
async function loadOlder() {
  if (!hasMore.value || loadingOlder.value || !oldestBefore) return
  if (!props.groupId || !props.sessionId) return
  const el = scroller.value
  const prevHeight = el ? el.scrollHeight : 0
  const prevTop = el ? el.scrollTop : 0
  loadingOlder.value = true
  try {
    const page = await api.getMessages(props.groupId, props.sessionId, {
      before: oldestBefore,
      limit: PAGE
    })
    const older = (page?.messages || []).map(withMeta)
    if (older.length) {
      messages.value = [...older, ...messages.value]
      loadedTurns += page?.count || 0
    }
    hasMore.value = !!page?.hasMore
    oldestBefore = page?.before || ''
    await nextTick()
    const box2 = scroller.value
    if (box2) {
      box2.scrollTop = box2.scrollHeight - prevHeight + prevTop
      // 这次是我们自己拨的，别被 onScroll 当成用户滚离底部
      selfTop = box2.scrollTop
    }
  } catch (e) {
    logFrontend('warn', `加载更早的消息失败: ${e?.message || e}`)
  } finally {
    loadingOlder.value = false
  }
}

/**
 * 往上滚滚轮：立刻停止跟随。
 *
 * <p>只靠 scroll 事件判断会晚一帧（滚轮已经动了、下一帧才被拨回去），滚轮先停最跟手。
 */
function onWheel(e) {
  if (e.deltaY >= 0) return
  const el = scroller.value
  // 内容还没长到能滚：忽略，否则会把跟随状态永久关掉
  if (!el || el.scrollHeight - el.clientHeight <= STICK_PX) return
  stickBottom.value = false
}

/**
 * 滚到底部。
 *
 * <p>合并同一帧内的多次请求：流式期间每个 delta 都会调到这里，而读
 * {@code scrollHeight} 会强制同步布局（reflow），逐个执行会把主线程占满 ——
 * 表现就是生成回答时界面点不动。
 *
 * @param {boolean} [force] 用户主动要求（发消息 / 切会话）：无条件回到底部并恢复跟随
 */
function scrollToBottom(force = false) {
  if (force) stickBottom.value = true
  if (!stickBottom.value) return
  if (scrollScheduled) return
  scrollScheduled = true
  raf(() => {
    scrollScheduled = false
    const el = scroller.value
    if (!el) return
    el.scrollTop = el.scrollHeight
    // 记下落点（会被钳到「底部」），供 onScroll 认领这次事件
    selfTop = el.scrollTop
  })
}

const running = computed(() => !!props.stream?.running)

/** 生成中改提示语：此刻回车是「排队」而不是「发送」 */
const placeholder = computed(() =>
  running.value
    ? '生成中… 回车可先排队，这一轮结束后自动发出'
    : '输入内容，Enter 发送 / Shift + Enter 换行'
)

/** 归一化正文：去掉全部空白 */
function normText(s) {
  return String(s == null ? '' : s).replace(/\s+/g, '')
}

/**
 * 流式正文是否已被「落库的权威正文」覆盖。
 *
 * <p>不能直接比字符串相等：流式那份是逐 token 拼出来的，落库那份由会话状态装配
 * （一轮里多段回答之间补 {@code \n\n}、两侧还可能各自裁掉首尾空白），差一个字符就会被
 * 判成「两条回答」，界面上于是叠出一条几乎一模一样的 —— 也就是「响应会重复」。
 *
 * <p>也不能只看包含关系：两次订阅同一消息流时，落库版本可能与本地增量重叠几个字
 * （两份口径不同、长度交替领先），那种情况谁也不是谁的子串。所以按
 * 「公共前缀 + 公共后缀占较短一方的比例」来判：同一段回答无论中间差几个字、
 * 末尾重复几个字，比例都接近 1；不是同一段回答（上一轮那条、或另一轮的开头）会从
 * 头就分叉，比例很低。
 */
function sameAnswer(stored, streamed) {
  const a = normText(stored)
  const b = normText(streamed)
  if (!a || !b) return false
  if (a === b) return true
  // 长度差太多直接判不同，省掉逐字符扫描（也避免把上一轮那条短回答误判成本轮正文）
  if (Math.min(a.length, b.length) < Math.max(a.length, b.length) * 0.6) return false
  return commonRatio(a, b) >= 0.9
}

/** 公共前缀 + 公共后缀（互不重叠）占较短一方的比例 */
function commonRatio(a, b) {
  const n = Math.min(a.length, b.length)
  let head = 0
  while (head < n && a[head] === b[head]) head += 1
  let tail = 0
  while (tail < n - head && a[a.length - 1 - tail] === b[b.length - 1 - tail]) tail += 1
  return (head + tail) / n
}

/**
 * 输入法是否正在组合输入。
 *
 * <p>自己维护而不是用 `e.isComposing`：JavaFX WebView 里那个字段可能恒为 true，
 * 会让回车彻底失效（表现为「按回车只是换行」）。
 */
const composing = ref(false)

/**
 * 生成中「耗时」的秒表：只在 running 时每秒 +1，让那行小字在思考过程中就在走。
 * 不加这个的话耗时只有等本轮结束才有值（原生的结束事件才带最终耗时）。
 */
const nowTs = ref(Date.now())
let tickTimer = 0
watch(
  () => props.stream?.running,
  (on) => {
    clearInterval(tickTimer)
    if (!on) return
    nowTs.value = Date.now()
    tickTimer = setInterval(() => {
      nowTs.value = Date.now()
    }, 1000)
  },
  { immediate: true }
)
onUnmounted(() => clearInterval(tickTimer))

const items = computed(() => {
  // pending 里是「刚发出去、还没落库」的几条用户消息：条数很少，这里现算 meta 不会影响性能；
  // 历史消息的 meta 已经在 load() 时算好挂上（见 withMeta 的注释）。
  const list = [...messages.value, ...pending.value.map(withMeta)]
  const st = props.stream
  if (!st) return list

  // 生成中的耗时：原生的结束事件才带最终耗时，这里用开始时间 + 每秒 tick 现算
  const startedAt = st.startedAt || 0
  const liveDuration = st.durationMs
    || (st.running && startedAt ? Math.max(0, nowTs.value - startedAt) : 0)

  const live = {
    role: 'assistant',
    content: st.content,
    reasoning: st.reasoning,
    // 光标只跟 running 走：写死 true 会让生成结束后光标一直闪
    streaming: !!st.running,
    // 时间取本轮开始时刻，这样「思考中」就有东西可显示
    timestamp: startedAt ? new Date(startedAt).toISOString() : '',
    // 本轮耗时 / token：耗时前端自算，token 来自 AgentScope 的 MODEL_CALL_END 事件
    durationMs: liveDuration,
    inputTokens: st.inputTokens || 0,
    outputTokens: st.outputTokens || 0,
    totalTokens: st.totalTokens || 0,
    // 本轮的工具调用过程（AgentScope 的 TOOL_CALL_* / TOOL_RESULT_* 事件）
    tools: st.tools || [],
    // 本轮涉及的文件（来自事件流的 CUSTOM(file)，见 GroupView 的事件订阅）
    files: st.files || [],
    widgets: st.widgets || [],
    confirmations: [],
    threadId: st.threadId || ''
  }
  // 生成中也要有那行小字（耗时每秒变、token 随事件累加）
  live.meta = metaParts(live)

  if (!st.running && !st.content && !st.reasoning && !live.tools.length) {
    if (st.error) {
      list.push({ role: 'assistant', content: '', error: st.error })
    }
    return list
  }

  // 生成结束后这条回答会被写进会话状态，权威版本由 load() 读回来（带时间与 token）。
  // 那时不要再叠一条 —— 否则界面上会出现两条一模一样的回答。
  const last = list[list.length - 1]
  if (!st.running && last && last.role === 'assistant' && sameAnswer(last.content, st.content)) {
    // 并进权威那条的只有「本轮过程信息」：耗时（前端自算或刚落盘）、思考与工具调用（会话状态里没有）
    const merged = {
      ...last,
      durationMs: last.durationMs || live.durationMs,
      reasoning: last.reasoning || live.reasoning,
      tools: live.tools.length ? live.tools : last.tools,
      // 卡片/文件只来自本轮事件流，落库那条权威消息里没有 —— 合并时若不带上，
      // 生成期间显示的 widget / 文件卡片会在本轮结束重载后整批消失。
      widgets: live.widgets?.length ? live.widgets : (last.widgets || []),
      files: live.files?.length ? live.files : (last.files || [])
    }
    // meta 是加载时算好挂在消息上的，这里 durationMs 变了就必须重算，
    // 否则耗时永远不会出现在那行小字里（只有最后一条，开销可以忽略）
    merged.meta = metaParts(merged)
    return [...list.slice(0, -1), merged]
  }

  // 走到这里说明两份正文没能对上，界面上会多出一条。记一条日志便于定位：
  // 两份分别来自「逐 token 拼接」与「会话状态装配」，口径不同时长度就会不同。
  // 长度按归一化后报：落库那份多段之间补的 \n\n 是空白，报原始长度会误导。
  if (!st.running && last && last.role === 'assistant' && st.content) {
    logFrontend(
      'warn',
      `回答未与落库版本对齐（界面会多一条）：落库 ${normText(last.content).length} 字 / 流式 ${normText(st.content).length} 字`
    )
  }

  list.push(live)
  return list
})

// ---------- 元信息格式化 ----------

function fmtTime(s) {
  if (!s) return ''
  const d = new Date(s)
  if (!isNaN(d.getTime())) {
    const p = (n) => String(n).padStart(2, '0')
    // 日期 + 分钟精度。秒对聊天记录没有信息量，但日期必须有：
    // 跨天回看时只有 "15:01" 根本分不清是哪天。
    return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} ` +
      `${p(d.getHours())}:${p(d.getMinutes())}`
  }
  // 后端给的可能已是可读串（如 "2026-11-30 15:01:12"），WebKit 解析不了就截到分钟
  const m = String(s).match(/(\d{4}-\d{2}-\d{2})[ T](\d{1,2}:\d{2})/)
  if (m) return `${m[1]} ${m[2]}`
  const hm = String(s).match(/(\d{1,2}:\d{2})/)
  return hm ? hm[1] : String(s)
}

function fmtDuration(ms) {
  if (!ms || ms <= 0) return ''
  if (ms < 1000) return ms + 'ms'
  const sec = ms / 1000
  if (sec < 60) return sec.toFixed(1) + 's'
  const min = Math.floor(sec / 60)
  return min + '分' + Math.round(sec - min * 60) + '秒'
}

/** 回答下方那行小字：时间 · 耗时 · token */
function metaParts(m) {
  const out = []
  const t = fmtTime(m.timestamp)
  if (t) out.push(t)
  const d = fmtDuration(m.durationMs)
  if (d) out.push('耗时 ' + d)
  if (m.totalTokens > 0) {
    out.push(m.totalTokens.toLocaleString() + ' tokens')
  }
  // debug：每条消息挂上本轮 threadId（历史来自后端 MessageView，实时来自 stream state）
  if (m.threadId) out.push('threadId ' + m.threadId)
  return out
}

/**
 * 预先把 meta 挂到消息上（用户提问和模型回答都要）。
 *
 * <p>用户消息只有时间，没有耗时 / token —— {@link metaParts} 对这些字段本来就取不到，会自然跳过。
 *
 * <p>必须在加载时算一次而不是模板里现算：流式期间每帧都会重渲染整个列表，
 * 几十条历史消息 × 每秒几十次格式化会明显吃主线程（见 load() 里的注释）。
 */
function withMeta(m) {
  return m.role === 'assistant' || m.role === 'user' ? { ...m, meta: metaParts(m) } : m
}

// ---------- 工具调用卡片 ----------

/** 工具名 → 图标。工具名由后端/AgentScope 给（英文），认不出就用通用扳手 */
const TOOL_ICONS = {
  read_file: '📖',
  write_file: '✏️',
  edit_file: '✏️',
  list_files: '📂',
  glob: '🔍',
  grep: '🔍',
  bash: '⌨️',
  shell: '⌨️',
  execute_command: '⌨️',
  web_search: '🌐',
  web_fetch: '🌐'
}

const TOOL_LABELS = {
  read_file: '读取文件',
  write_file: '写入文件',
  edit_file: '编辑文件',
  list_files: '列出目录',
  glob: '查找文件',
  grep: '搜索内容',
  bash: '执行命令',
  shell: '执行命令',
  execute_command: '执行命令',
  web_search: '联网搜索',
  web_fetch: '抓取网页'
}

function toolIcon(name) {
  return TOOL_ICONS[name] || '🔧'
}

function toolLabel(name) {
  return TOOL_LABELS[name] || name
}

/**
 * 结果可能是整个文件的内容（几十 KB），卡片折叠态只给一段摘要。
 *
 * 只处理前 400 个字符再压空白：对全文跑正则的代价与文件大小成正比，
 * 而这个函数每次重渲染都会被调用（流式期间每秒几十次）。
 */
function shortResult(s) {
  const src = String(s == null ? '' : s)
  if (!src) return ''
  const head = src.length > 400 ? src.slice(0, 400) : src
  const t = head.trim().replace(/\s+/g, ' ')
  return t.length > 160 ? t.slice(0, 160) + '…' : t
}

const suggestions = [
  { icon: '📝', text: '帮我把下面这段会议记录整理成结构化纪要' },
  { icon: '📊', text: '把这份周报数据汇总成表格并给出趋势结论' },
  { icon: '✉️', text: '起草一封项目延期的对外沟通邮件' },
  { icon: '🔍', text: '总结这份合同的付款条款和风险点' }
]

/**
 * 载入权威历史（默认只取最新 PAGE 轮）。
 *
 * @param {boolean} [keepWindow] 本轮结束时重载：按已加载的轮数取，
 *        免得把用户往上翻出来的历史又缩回 10 轮。
 */
async function load(keepWindow = false) {
  try {
    if (!props.groupId || !props.sessionId) {
      messages.value = []
      hasMore.value = false
      oldestBefore = ''
      loadedTurns = 0
      return
    }
    const limit = keepWindow ? Math.max(PAGE, loadedTurns) : PAGE
    const page = await api.getMessages(props.groupId, props.sessionId, { limit })
    const list = page?.messages || []
    // 元信息（时间 · 耗时 · token）在这里算一次并挂到消息上。
    // 放到模板里现算的话，流式期间每次重渲染都要对**每一条**历史回答重算
    // （toLocaleTimeString 不便宜），几十条 × 每秒几十次会明显吃主线程。
    // 文件（files）由后端按轮次挂好，这里不再拼。
    const msgs = list.map(withMeta)
    messages.value = msgs
    pending.value = []
    hasMore.value = !!page?.hasMore
    oldestBefore = page?.before || ''
    loadedTurns = page?.count || 0
    await nextTick()
    scrollToBottom()
  } catch (e) {
    logFrontend('warn', `加载会话消息失败: ${e?.message || e}`)
  } finally {

    // 告诉外层「权威历史已经就位」。排队中的下一条必须等这一跳完成再发：
    // 立刻发的话新一轮会在这个 tick 里把 running 置回 true，上面那条
    // 「seq 变化 → 重载」就被 running 守卫挡掉，上一轮的回答会在界面上整条消失。
    // 接口失败也要发，否则队列会一直等一个不会到来的信号。
    emit('reloaded', props.sessionId)
  }
}

watch(
  () => props.sessionId,
  (sid, prevSid) => {
    // 草稿按会话存：先把当前会话打了一半的收起来，再还原目标会话的
    if (prevSid) {
      drafts[prevSid] = input.value
      attachmentsBySession[prevSid] = attachments.value.slice()
    }
    input.value = drafts[sid] || ''
    attachments.value = (attachmentsBySession[sid] || []).slice()
    pending.value = []
    // 换会话：跟随状态归位，新会话从底部开始看
    stickBottom.value = true
    selfTop = -1
    load()
  },
  { immediate: true }
)

// 本轮结束（finishTurn）后由外层递增 seq，触发一次权威数据重载。
//
// running 守卫是必须的：新一轮开始时 resetStream 也会递增 seq（手动发送同理），
// 那种情况下重载会立刻把 pending 里刚补的「我」的气泡清掉，用户的问题一闪就没了。
// 也正因为这个守卫，外层不能在本轮结束后立刻出队下一轮 —— 那会把 running 又置回 true，
// 这次重载被顶掉，上一轮的回答在界面上整条消失（详见 GroupView.finishTurn）。
watch(
  () => props.stream?.seq,
  () => {
    // keepWindow=true：按已加载的轮数重载，用户翻出来的历史不会被缩回 10 轮
    if (!running.value) load(true)
  }
)

watch(
  () => [props.stream?.content, props.stream?.reasoning, items.value.length],
  () => scrollToBottom()
)

/**
 * 队列自动发出的一条：补一个本地「我」的气泡。
 *
 * <p>手动发送时是 submit() 自己 push 的；队列是外层发的，不补这一下，这一轮生成
 * 期间就看不到自己的问题（消息落库后要等这一轮结束 load() 才回来）。
 */
watch(
  () => props.queueSent?.at,
  () => {
    const v = props.queueSent
    if (!v || v.sid !== props.sessionId || !v.text) return
    pending.value.push({ role: 'user', content: v.text, timestamp: new Date().toISOString() })
    nextTick(scrollToBottom)
  }
)

/**
 * 提交输入框内容。
 *
 * <p>生成中（或队列里还有没发出去的）不再「按了没反应」，而是排进待发送队列 ——
 * 输入框上方那一条条，可以攒好几条、插队、改文字、取消；这一轮结束由外层依次发出。
 * 停在等人机交互答复时同理：那一轮没结束，也先排队。
 */

/** 图片附件：type 可能为空（原生文件框只给路径），再按扩展名兜一层 */
const IMG_EXT = /\.(png|jpe?g|gif|bmp|webp)$/i
function isImageAttach(a) {
  return (a.type || '').startsWith('image/') || IMG_EXT.test(a.name || '')
}

/** 上一次发送的附件（时间 + 路径）：用于丢弃晚到的原生回调，避免发送后 chip 又出现 */
let lastSentAt = 0
const lastSentPaths = new Set()

/**
 * 把磁盘上的文件加到 chip。
 *
 * 附件只记路径、不读内容：界面在 JavaFX WebView 里，FormData 一旦含 File 就整个
 * body 发不出去（实测 0 字节），所以上传必须绕开浏览器 —— 后端按路径直接复制文件。
 *
 * @param {Array} list [{path,name,size,type}]（原生文件框 / Ctrl+V 落盘后回调）
 */
function loadFilesByPath(list) {
  if (!list || !list.length) return
  // 刚发出去的那批附件：原生侧的回调偶尔会晚到（Ctrl+V 的 executeScript 排在同一帧末尾），
  // 不清掉的话发送完 chip 又会冒出来。1.5s 内同路径直接忽略。
  const justSent = Date.now() - lastSentAt < 1500 ? lastSentPaths : null
  const incoming = list.filter((f) => !(justSent && f.path && justSent.has(f.path)))
  if (!incoming.length) return
  for (const f of incoming) {
    const name = f.name || String(f.path).split(/[\\/]/).pop()
    // 去重：同路径，或同名同大小，视为同一个文件
    if (attachments.value.some((a) => a.path === f.path || (a.name === name && a.size === f.size))) continue
    attachments.value.push({
      path: f.path,
      name,
      size: f.size || 0,
      type: f.type || ''
    })
  }
  attachmentsBySession[props.sessionId] = attachments.value.slice()
}

/** 输入框左下角的 +：弹原生文件选择框，直接拿路径 */
async function pickFiles() {
  try {
    const r = await api.pickFiles()
    const files = r?.files || []
    if (!files.length) return
    loadFilesByPath(files)
  } catch (err) {
    emit('notify', '选择文件失败：' + (err?.message || err), 'error')
  }
}

function onPaste(e) {
  // 桌面壳里的文件粘贴由 JavaFX 侧读剪贴板（网页拿不到），这里只兜浏览器；
  // 但浏览器里拿到的 File 没有磁盘路径，后端收不了，所以直接引导用 + 按钮。
  const files = e.clipboardData?.files
  if (files && files.length) {
    e.preventDefault()
    emit('notify', '请点输入框左下角的 + 选择文件')
  }
}

/**
 * 拖拽文件：JavaFX WebView 走的是同一套 Pasteboard（PasteboardJava.cpp 里
 * fileTypeFollowingSymlinks 等未实现），和粘贴文件一样拿不到 File 对象，
 * 所以这条路径只在浏览器里可用；桌面壳里明确提示改用 + 按钮，避免「拖了没反应」。
 */
function onDragOver(e) {
  if (!e.dataTransfer) return
  e.preventDefault()
  e.dataTransfer.dropEffect = 'copy'
}

function onDrop(e) {
  e.preventDefault()
  // 拖拽在 JavaFX WebView 里拿不到文件（同一套 Pasteboard 未实现），
  // 浏览器里拿到的 File 又没有磁盘路径 —— 统一引导用 + 按钮（走原生文件框拿路径）。
  emit('notify', '请点输入框左下角的 + 选择文件')
}

function removeAttachment(i) {
  attachments.value.splice(i, 1)
  attachmentsBySession[props.sessionId] = attachments.value.slice()
}

function submit() {
  const text = input.value.trim()
  // 附件只有路径（文件不经过浏览器，后端按路径复制）
  const files = attachments.value.slice()
  if (!text && !files.length) return
  input.value = ''
  drafts[props.sessionId] = ''
  // 记住这批刚发出去的，晚到的原生回调据此丢弃
  lastSentAt = Date.now()
  lastSentPaths.clear()
  for (const f of files) if (f.path) lastSentPaths.add(f.path)
  attachments.value = []
  attachmentsBySession[props.sessionId] = []
  // 再补一次清理：切会话/加载历史等逻辑在同一帧内可能把旧数组写回来
  nextTick(() => {
    if (!attachments.value.length) return
    if (attachments.value.some((a) => files.includes(a))) {
      attachments.value = attachments.value.filter((a) => !files.includes(a))
      attachmentsBySession[props.sessionId] = attachments.value.slice()
    }
  })
  // 气泡里显示附件名（模型侧收到的是路径清单，由 ChatService 注入）
  const bubble = files.length
    ? text + (text ? '\n\n' : '') + files.map((a) => '[附件] ' + a.name).join('\n')
    : text
  if (running.value || props.queue.length) {
    emit('enqueue', text, files)
    return
  }
  pending.value.push({ role: 'user', content: bubble, timestamp: new Date().toISOString() })
  emit('send', text, files)
  // 自己发的消息：无条件回到底部并恢复跟随
  nextTick(() => scrollToBottom(true))
}

function onKeydown(e) {
  // 同时认 key 与 keyCode：不同 WebKit 版本给的字段不完全一致
  const isEnter = e.key === 'Enter' || e.keyCode === 13
  if (!isEnter) return
  // keyCode 229 = 这个按键正被输入法消化（此时回车用于确认候选词）
  const imeBusy = composing.value || e.keyCode === 229
  if (e.shiftKey || imeBusy) {
    if (imeBusy) {
      // 记一条：打包环境里回车不发送时，这条日志能立刻区分「被输入法吃掉」还是别的原因
      logFrontend('info', `回车交给输入法处理（组合中）key=${e.key} keyCode=${e.keyCode}`)
    }
    return
  }
  // 生成中不再吞掉回车：此时回车＝把内容排进队列（见 submit）
  e.preventDefault()
  submit()
}

function useSuggestion(text) {
  input.value = text
  drafts[props.sessionId] = text
  nextTick(() => box.value?.focus())
}

// 正文渲染交给 markdown-it（见文件顶部），这里不再做「按 ``` 分段」的土办法

onMounted(() => {
  // Ctrl+V 粘贴文件：JavaFX 侧读到系统剪贴板里的文件后，落盘并把路径回调到这里。
  // （网页 JS 拿不到 clipboardData.files，WebKit 的 Pasteboard 相关方法未实现。）
  if (typeof window !== 'undefined') window.__jagentPasteFiles = loadFilesByPath
  scrollToBottom(true)
})
</script>

<template>
  <div class="chat">
    <!-- 滚动容器保持原生 div：跟随滚动的逻辑直接读写 scrollTop，
         el-scrollbar 的真实滚动节点在内部 wrap 上，取起来反而绕。 -->
    <div ref="scroller" class="messages" @scroll="onScroll" @wheel="onWheel">
      <!-- 历史分页：打开会话只恢复最近 10 轮，往上滚到这里继续取更早的一页 -->
      <div v-if="hasMore" class="older" @click="loadOlder">
        {{ loadingOlder ? '正在加载更早的消息…' : '↑ 继续上滑加载更早的消息' }}
      </div>

      <div v-if="!items.length" class="welcome">
        <BrandMark :size="46" />
        <h2 class="welcome-title">有什么可以帮你？</h2>
        <p class="welcome-sub">公文写作、会议纪要、数据汇总、代码改动 —— 在你选的项目目录里直接动手</p>
        <div class="suggestions">
          <button
            v-for="s in suggestions"
            :key="s.text"
            type="button"
            class="suggestion"
            @click="useSuggestion(s.text)"
          >
            <span class="ico">{{ s.icon }}</span>
            <span class="txt">{{ s.text }}</span>
          </button>
        </div>
      </div>

      <div v-for="(m, i) in items" :key="i" class="row" :class="m.role">
        <div class="bubble">
          <el-collapse v-if="m.reasoning" class="reasoning">
            <el-collapse-item title="思考过程" name="r">
              <div class="reasoning-body">{{ m.reasoning }}</div>
            </el-collapse-item>
          </el-collapse>

          <!-- 工具调用过程：默认折叠，一次任务可能读十几个文件 -->
          <el-collapse v-if="m.tools && m.tools.length" class="tools">
            <el-collapse-item v-for="t in m.tools" :key="t.id" :name="t.id">
              <template #title>
                <span class="tool-ico">{{ toolIcon(t.name) }}</span>
                <span class="tool-name">{{ toolLabel(t.name) }}</span>
                <el-tag v-if="t.status === 'done'" size="small" type="success" class="tool-tag">完成</el-tag>
                <el-tag v-else size="small" type="warning" class="tool-tag">执行中</el-tag>
              </template>
              <div v-if="t.args" class="tool-line">
                <span class="tool-k">参数</span><code>{{ t.args }}</code>
              </div>
              <div v-if="t.result" class="tool-line">
                <span class="tool-k">结果</span><code>{{ shortResult(t.result) }}</code>
              </div>
            </el-collapse-item>
          </el-collapse>

          <!-- 正文：生成中走纯文本（只更新文本节点），结束后再渲染 Markdown -->
          <div v-if="m.streaming && m.content" class="text plain">{{ m.content }}</div>
          <MarkdownBlock v-else-if="m.content" :text="m.content" />

          <!-- 生成中状态：放在回答气泡里（正文还没出来时显示「正在生成…」） -->
          <div v-if="m.streaming" class="streaming-status">
            <span class="spinner"></span>
            <span>{{ m.content ? '正在生成…' : '正在思考…' }}</span>
            <span v-if="m.content" class="caret"></span>
          </div>

          <!-- 历史消息上挂的人机确认：未作答的可点开作答；已作答的可点开看当时的答案快照 -->
          <div v-if="m.confirmations && m.confirmations.length" class="confirms">
            <el-button
              v-for="c in m.confirmations"
              :key="c.replyId"
              text
              size="small"
              :type="activeReplyId === c.replyId ? 'warning' : (c.answered ? 'info' : 'primary')"
              @click="emit('confirm', { confirm: c, threadId: m.threadId })"
            >
              {{ activeReplyId === c.replyId
                 ? '收起表单'
                 : (c.answered ? '查看确认结果' : '等待确认 · 点击作答') }}
            </el-button>
          </div>

          <!-- 模型生成的卡片：来自事件流里的 CUSTOM(widget) 事件 -->
          <WidgetBlock
            v-for="w in m.widgets || []"
            :key="w.key"
            :title="w.title"
            :code="w.code"
          />

          <!-- 本轮涉及的文件：来自事件流里的 CUSTOM(file) 事件 -->
          <div v-if="m.files && m.files.length" class="files">
            <FileCard
              v-for="f in m.files"
              :key="f.path"
              :file="f"
              :active="previewPath === f.path"
              @notify="(t) => emit('notify', t)"
              @preview="(f) => emit('preview', f)"
            />
          </div>

          <el-alert v-if="m.error" :title="m.error" type="error" :closable="false" show-icon class="err" />

          <!-- 生成中也显示：时间 · 耗时（每秒走）· token（随事件累加）· threadId -->
          <div
            v-if="m.role === 'assistant' && !m.error && m.meta && m.meta.length"
            class="meta"
          >
            <span v-for="(p, pi) in m.meta" :key="pi">{{ p }}</span>
          </div>
        </div>

        <!-- 提问的时间放在气泡外面、下方右对齐：气泡里只留问题本身，时间不该跟着背景色走 -->
        <div v-if="m.role === 'user' && m.meta && m.meta.length" class="meta meta-outside">
          <span v-for="(p, pi) in m.meta" :key="pi">{{ p }}</span>
        </div>
      </div>
    </div>

    <div class="composer">
      <QueueList
        :items="queue"
        :paused="queuePaused"
        @top="(id) => emit('queue-top', id)"
        @edit="(p) => emit('queue-edit', p)"
        @remove="(id) => emit('queue-remove', id)"
        @reorder="(p) => emit('queue-reorder', p)"
        @notify="(t) => emit('notify', t)"
        @resume="emit('queue-resume')"
      />

      <!-- 人机确认：替换输入框原地显示表单（不弹框），填完提交恢复同一轮 -->
      <ConfirmDialog
        v-if="activeConfirm"
        :confirm="activeConfirm.confirm"
        :thread-id="activeConfirm.threadId"
        :readonly="activeConfirm.readonly"
        :group-id="activeConfirm.groupId || groupId"
        :session-id="activeConfirm.sessionId || sessionId"
        :model-id="activeConfirm.modelId || modelId"
        @close="emit('confirm-close')"
        @done="(v) => emit('confirm-done', v)"
      />

      <div v-else class="composer-box" @paste="onPaste" @drop="onDrop" @dragover="onDragOver">
        <div v-if="attachments.length" class="attach-list">
          <div v-for="(a, i) in attachments" :key="(a.path || a.name) + i" class="attach-chip">
            <svg v-if="isImageAttach(a)" class="attach-icon"
                 viewBox="0 0 24 24" width="13" height="13" fill="none"
                 stroke="currentColor" stroke-width="2"
                 stroke-linecap="round" stroke-linejoin="round">
              <rect x="3" y="3" width="18" height="18" rx="2"/>
              <circle cx="8.5" cy="8.5" r="1.5"/>
              <path d="M21 15l-5-5L5 21"/>
            </svg>
            <svg v-else class="attach-icon" viewBox="0 0 24 24" width="13" height="13" fill="none"
                 stroke="currentColor" stroke-width="2"
                 stroke-linecap="round" stroke-linejoin="round">
              <path d="M21.44 11.05l-9.19 9.19a6 6 0 0 1-8.49-8.49l9.19-9.19a4 4 0 0 1 5.66 5.66l-9.2 9.19a2 2 0 0 1-2.83-2.83l8.49-8.48"/>
            </svg>
            <span class="attach-name">{{ a.name }}</span>
            <span class="attach-remove" title="移除附件" @click="removeAttachment(i)">×</span>
          </div>
        </div>
        <el-input
          ref="box"
          v-model="input"
          type="textarea"
          :rows="2"
          resize="none"
          :placeholder="placeholder"
          class="composer-input"
          @keydown="onKeydown"
          @compositionstart="composing = true"
          @compositionend="composing = false"
        />

        <div class="composer-actions">
          <div class="composer-left">
            <el-tooltip content="选择要发送的文件" placement="top" :show-after="400">
              <el-button
                text
                size="small"
                class="attach-btn"
                :disabled="running"
                @click="pickFiles"
              >
                <svg viewBox="0 0 24 24" width="15" height="15" fill="none"
                     stroke="currentColor" stroke-width="2"
                     stroke-linecap="round">
                  <path d="M12 5v14M5 12h14"/>
                </svg>
              </el-button>
            </el-tooltip>
          </div>
          <div class="composer-right">
            <span
              v-if="balanceText"
              class="balance-chip"
              :class="{ low: balance && !balance.available }"
              :title="balanceTitle"
              @click="emit('refresh-balance')"
            >{{ balanceText }}</span>
            <el-select
              v-if="models.length"
              :model-value="modelId"
              size="small"
              :disabled="running"
              class="pick model-pick"
              title="切换当前会话使用的模型（会记住）"
              @change="(v) => emit('pick-model', v)"
            >
              <el-option-group v-if="models.some((m) => m.preset)" label="预设">
                <el-option
                  v-for="m in models.filter((x) => x.preset)"
                  :key="m.id"
                  :label="(m.name || m.id) + (m.hasApiKey ? '' : '（未配 Key）')"
                  :value="m.id"
                />
              </el-option-group>
              <el-option-group v-if="models.some((m) => !m.preset)" label="自定义">
                <el-option
                  v-for="m in models.filter((x) => !x.preset)"
                  :key="m.id"
                  :label="(m.name || m.id) + (m.hasApiKey ? '' : '（未配 Key）')"
                  :value="m.id"
                />
              </el-option-group>
            </el-select>

            <div class="send-btns">
              <el-button v-if="running" :loading="stopping" @click="emit('stop')">
                {{ stopping ? '停止中…' : '停止' }}
              </el-button>
              <el-button
                type="primary"
                :disabled="!input.trim() && !attachments.length"
                :title="running ? '生成中提交会排进上方的队列，这一轮结束后自动发出' : ''"
                @click="submit"
              >
                {{ running ? '排队发送' : '发送' }}
              </el-button>
            </div>
          </div>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.chat {
  flex: 1;
  display: flex;
  flex-direction: column;
  min-height: 0;
}

/*
 * 宽度：与输入框同一套规则 —— 左右各留 6%，随窗口按比例走（88%）。
 * 不再锁 760px 死宽：宽屏用户嫌窄，窄屏又白占两侧留白。
 */
.messages {
  flex: 1;
  overflow-y: auto;
  padding: 28px 6% 8px;
  /* 不要用 scroll-behavior: smooth：跟随滚动每 16ms 拨一次 scrollTop，
     平滑动画会被反复打断重启，WebKit 里表现为整页动画不停 + 用户滚轮被顶回去 */
}

.older {
  margin: 0 auto 20px;
  width: fit-content;
  font-size: 12.5px;
  color: var(--text-3);
  cursor: pointer;
  user-select: none;
  padding: 5px 12px;
  border-radius: 20px;
  border: 1px solid var(--border);
  background: var(--panel);
}

.older:hover {
  color: var(--text-2);
  border-color: var(--border-strong);
}

/* ---------- 空态 ---------- */

.welcome {
  max-width: 620px;
  margin: 9vh auto 0;
  display: flex;
  flex-direction: column;
  align-items: center;
  text-align: center;
}

.welcome-title {
  margin: 18px 0 8px;
  font-size: 23px;
  font-weight: 600;
  letter-spacing: -0.2px;
  color: var(--text);
}

.welcome-sub {
  margin: 0 0 30px;
  color: var(--text-3);
  font-size: 14.5px;
  line-height: 1.7;
}

.suggestions {
  width: 100%;
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 8px;
  text-align: left;
}

/* 建议项：描边按钮，和输入框同一套圆角与边框，不加重阴影 */
.suggestion {
  display: flex;
  align-items: flex-start;
  gap: 9px;
  padding: 12px 14px;
  border-radius: 10px;
  border: 1px solid var(--border);
  background: var(--panel);
  color: var(--text-2);
  font-family: inherit;
  font-size: 14.5px;
  line-height: 1.6;
  text-align: left;
  cursor: pointer;
  transition: border-color 0.15s, background 0.15s, color 0.15s;
}

.suggestion:hover {
  border-color: var(--border-strong);
  background: var(--panel-2);
  color: var(--text);
}

.suggestion .ico {
  flex: none;
  line-height: 1.4;
  opacity: 0.75;
}

/* ---------- 消息 ---------- */

.row {
  display: flex;
  margin-bottom: 22px;
}

.row.user {
  justify-content: flex-end;
  /* 时间行在气泡下方（.meta-outside 绝对定位），这里给它留出高度 */
  position: relative;
  padding-bottom: 15px;
  margin-bottom: 8px;
}

/* 助手：没有气泡、没有头像 —— 正文直接铺在底色上，最接近文档的读感 */
.bubble {
  max-width: 100%;
  font-size: 14.5px;
  line-height: 1.75;
  color: var(--text);
  word-break: break-word;
}

/* 用户：右侧浅暖灰块，无边框无阴影，靠底色区分说话方 */
.row.user .bubble {
  max-width: 80%;
  padding: 9px 15px;
  border-radius: 14px;
  border-top-right-radius: 5px;
  background: #ebe6dd;
  color: var(--text);
}

/* 气泡外的时间行：贴着行的右下角 */
.meta-outside {
  position: absolute;
  right: 2px;
  bottom: 0;
  margin-top: 0;
  font-size: 10.5px;
}

/* 系统提示（如「较早的对话已压缩」）：居中的一行小字，不像任何一方说的话 */
.row.system {
  justify-content: center;
  margin-bottom: 18px;
}

.row.system .bubble {
  max-width: 82%;
  padding: 4px 12px;
  border-radius: 20px;
  background: transparent;
  border: 1px dashed var(--border);
  color: var(--text-3);
  font-size: 12.5px;
  line-height: 1.6;
  text-align: center;
}

.text {
  line-height: 1.75;
  word-break: break-word;
}

.text.plain {
  white-space: pre-wrap;
}

/* ---------- 思考过程 / 工具调用（压到「一行小标题」的密度） ---------- */

.reasoning,
.tools {
  margin-bottom: 10px;
  border: none;
}

.reasoning :deep(.el-collapse-item__header),
.tools :deep(.el-collapse-item__header) {
  height: auto;
  min-height: 26px;
  padding: 0 8px 0 2px;
  font-size: 13px;
  line-height: 1.9;
  color: var(--text-3);
  background: transparent;
  border: none;
  border-radius: 6px;
}

.reasoning :deep(.el-collapse-item__header:hover),
.tools :deep(.el-collapse-item__header:hover) {
  background: rgba(38, 36, 31, 0.035);
  color: var(--text-2);
}

.tools :deep(.el-collapse-item__header) {
  color: var(--text-2);
}

.reasoning :deep(.el-collapse-item__wrap),
.tools :deep(.el-collapse-item__wrap) {
  border: none;
  background: transparent;
}

.reasoning :deep(.el-collapse-item__content),
.tools :deep(.el-collapse-item__content) {
  padding: 4px 2px 6px;
  font-size: 13px;
}

.reasoning-body {
  white-space: pre-wrap;
  color: var(--text-3);
  border-left: 2px solid var(--border);
  padding-left: 10px;
  line-height: 1.7;
}

.tools :deep(.el-collapse-item) {
  margin-bottom: 2px;
}

.tool-ico {
  flex: none;
  margin-right: 6px;
  opacity: 0.8;
}

.tool-name {
  font-weight: 500;
}

.tool-tag {
  margin-left: 8px;
  transform: scale(0.88);
  transform-origin: left center;
}

.tool-line {
  display: flex;
  gap: 8px;
  margin-top: 4px;
  align-items: baseline;
  color: var(--text-3);
}

.tool-k {
  flex: none;
}

.tool-line code {
  font-family: var(--el-font-family-mono);
  font-size: 11.5px;
  white-space: pre-wrap;
  word-break: break-all;
  color: var(--text-2);
}

/* ---------- 文件卡片 ---------- */

.confirms {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin: 4px 0;
}


.files {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin-top: 10px;
}

.files :deep(.file-card) {
  flex: 0 0 calc(50% - 4px);
  max-width: calc(50% - 4px);
}

.caret {
  display: inline-block;
  width: 2px;
  height: 15px;
  margin-left: 2px;
  background: var(--accent);
  vertical-align: -2px;
  animation: blink 1.1s steps(2) infinite;
}

/* 生成中状态（在回答气泡里）：小旋转环 + 文字 */
.streaming-status {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  color: var(--text-3);
  margin-top: 6px;
}
.streaming-status .spinner {
  width: 11px;
  height: 11px;
  flex: none;
  border-radius: 50%;
  border: 1.5px solid var(--border-strong, #d1d5db);
  border-top-color: var(--accent);
  animation: spin 0.9s linear infinite;
}
@keyframes spin { to { transform: rotate(360deg); } }

@keyframes blink {
  50% {
    opacity: 0;
  }
}

.err {
  margin-top: 10px;
  padding: 6px 12px;
  border-radius: 8px;
}

/* 元信息（模型 / 耗时 / token）：等宽小字，像一条注脚 */
.meta {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  margin-top: 10px;
  font-family: var(--el-font-family-mono);
  font-size: 11px;
  color: var(--text-3);
  user-select: text;
}

.meta span + span::before {
  content: '·';
  margin-right: 6px;
  opacity: 0.6;
}

/* ---------- 输入区 ---------- */

.composer {
  /* 输入框不再跟正文共用 760px 阅读栏：左右各留 6%，宽度随窗口走（88%）。
     正文仍是窄栏 —— 读长文要短行，写输入要顺手，两者目的不同。 */
  padding: 10px 6% 22px;
}

.composer-box {
  background: var(--panel);
  border: 1px solid var(--border);
  border-radius: 14px;
  padding: 10px 12px 8px;
  transition: border-color 0.15s, box-shadow 0.15s;
}

/* 附件 chips（Ctrl+V / 拖拽进来的文件） */
.attach-list { display: flex; flex-wrap: wrap; gap: 6px; margin-bottom: 8px; }
.attach-chip {
  display: inline-flex; align-items: center; gap: 5px;
  max-width: 240px; padding: 4px 7px;
  background: var(--bg-2, #f3f4f6); border: 1px solid var(--border, #e5e7eb);
  border-radius: 7px; font-size: 12px;
}
.attach-name { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.attach-icon { flex: none; color: var(--text-3); }
.attach-remove { cursor: pointer; color: var(--text-3); font-size: 15px; line-height: 1; padding: 0 2px; }
.attach-remove:hover { color: var(--danger, #f56c6c); }

/* 聚焦时不换色、只加深边框 + 一圈极淡的暖色光晕 */
.composer-box:focus-within {
  border-color: var(--border-strong);
  box-shadow: var(--ring);
}

/* 输入框自己去边框：外层盒子已经是「输入框」了，再套一层边框会变成双线。
   rows=2 的默认高度约 48px，这里用 min-height 抬到 62px（约 +30%），
   比直接改 rows=3（+50%）更贴需求。 */
.composer-input :deep(.el-textarea__inner) {
  border: none;
  box-shadow: none;
  padding: 4px 2px 6px;
  background: transparent;
  font-size: 14.5px;
  line-height: 1.7;
  color: var(--text);
  min-height: 62px;
}

.composer-input :deep(.el-textarea__inner::placeholder) {
  color: var(--text-3);
}

.composer-actions {
  display: flex;
  align-items: center;
  /* 左边是附件按钮，右边是模型下拉 + 发送 */
  justify-content: space-between;
  gap: 10px;
  padding-top: 6px;
}

.composer-left {
  display: flex;
  align-items: center;
}

.attach-btn {
  font-size: 15px;
  line-height: 1;
  padding: 2px 6px;
  opacity: 0.75;
}
.attach-btn:hover { opacity: 1; }

.composer-right {
  display: flex;
  align-items: center;
  gap: 8px;
  flex: none;
}

.pick {
  width: 168px;
  flex: 0 0 auto;
}

.model-pick {
  width: 186px;
}

.model-pick :deep(.el-select__wrapper) {
  box-shadow: none;
  background: transparent;
  border: 1px solid transparent;
}

.model-pick :deep(.el-select__wrapper:hover) {
  background: rgba(38, 36, 31, 0.04);
}

/*
 * 余额：跟模型下拉同一行的次要信息。
 * 用 --text-3 的灰、12px，不加底色 —— 它只是「看一眼」的信息，不该和发送按钮抢注意力。
 * 余额不足时才染成 danger 色。
 */
.balance-chip {
  font-size: 12px;
  color: var(--text-3);
  font-variant-numeric: tabular-nums;
  padding: 2px 4px;
  border-radius: 6px;
  cursor: pointer;
  white-space: nowrap;
  transition: color 0.15s, background 0.15s;
}

.balance-chip:hover {
  color: var(--text-2);
  background: rgba(38, 36, 31, 0.04);
}

.balance-chip.low {
  color: var(--danger);
}

.send-btns {
  display: flex;
  align-items: center;
  gap: 8px;
  flex: none;
}

.send-btns :deep(.el-button) {
  height: 32px;
  padding: 0 16px;
  border-radius: 9px;
  font-size: 13px;
}
</style>
