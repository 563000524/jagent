<script setup>
import { computed, nextTick, onMounted, ref, watch } from 'vue'
import { api, logFrontend } from '../api/bridge'
import MarkdownBlock from './MarkdownBlock.vue'
import FileCard from './FileCard.vue'
import BrandMark from './BrandMark.vue'
import QueueList from './QueueList.vue'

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
  queuePaused: { type: Boolean, default: false }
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
  /** 权威历史重载完成（带 sessionId）：外层排队中的下一条要等这一跳 */
  'reloaded'
])

const messages = ref([])
const pending = ref([])
const input = ref('')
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
    const older = (page?.messages || []).map((m) =>
      m.role === 'assistant' ? { ...m, meta: metaParts(m) } : m
    )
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

const items = computed(() => {
  const list = [...messages.value, ...pending.value]
  const st = props.stream
  if (!st) return list

  const live = {
    role: 'assistant',
    content: st.content,
    reasoning: st.reasoning,
    // 光标只跟 running 走：写死 true 会让生成结束后光标一直闪
    streaming: !!st.running,
    // 本轮耗时 / token：耗时前端自算，token 来自 AgentScope 的 MODEL_CALL_END 事件
    durationMs: st.durationMs || 0,
    inputTokens: st.inputTokens || 0,
    outputTokens: st.outputTokens || 0,
    totalTokens: st.totalTokens || 0,
    // 本轮的工具调用过程（AgentScope 的 TOOL_CALL_* / TOOL_RESULT_* 事件）
    tools: st.tools || [],
    // 本轮涉及的文件（来自事件流的 CUSTOM(file)，见 GroupView 的事件订阅）
    files: st.files || []
  }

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
    // 并进权威那条的只有「本轮过程信息」：耗时（后端不落盘）、思考与工具调用（会话状态里没有）
    return [
      ...list.slice(0, -1),
      {
        ...last,
        durationMs: last.durationMs || live.durationMs,
        reasoning: last.reasoning || live.reasoning,
        tools: live.tools.length ? live.tools : last.tools
      }
    ]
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
    return d.toLocaleTimeString('zh-CN', { hour12: false })
  }
  // 后端给的可能已是可读串（如 "2026-09-24 17:00:00"），WebKit 解析不了就抓时间部分
  const m = String(s).match(/(\d{1,2}:\d{2}(:\d{2})?)/)
  return m ? m[1] : String(s)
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
  return out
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
    const msgs = list.map((m) => (m.role === 'assistant' ? { ...m, meta: metaParts(m) } : m))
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
  () => {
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
    pending.value.push({ role: 'user', content: v.text })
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
function submit() {
  const text = input.value.trim()
  if (!text) return
  input.value = ''
  if (running.value || props.queue.length) {
    emit('enqueue', text)
    return
  }
  pending.value.push({ role: 'user', content: text })
  emit('send', text)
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
  nextTick(() => box.value?.focus())
}

// 正文渲染交给 markdown-it（见文件顶部），这里不再做「按 ``` 分段」的土办法

onMounted(() => scrollToBottom(true))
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
          <el-card
            v-for="s in suggestions"
            :key="s.text"
            class="suggestion"
            shadow="hover"
            @click="useSuggestion(s.text)"
          >
            <span class="ico">{{ s.icon }}</span>
            <span class="txt">{{ s.text }}</span>
          </el-card>
        </div>
      </div>

      <div v-for="(m, i) in items" :key="i" class="row" :class="m.role">
        <div v-if="m.role === 'assistant'" class="avatar assistant">
          <BrandMark :size="28" />
        </div>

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

          <span v-if="m.streaming" class="caret"></span>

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

          <div
            v-if="m.role === 'assistant' && !m.streaming && !m.error && m.meta && m.meta.length"
            class="meta"
          >
            <span v-for="(p, pi) in m.meta" :key="pi">{{ p }}</span>
          </div>
        </div>

        <div v-if="m.role === 'user'" class="avatar user">我</div>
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

      <div class="composer-box">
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
          <div class="composer-right">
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
                :disabled="!input.trim()"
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

.messages {
  flex: 1;
  overflow-y: auto;
  padding: 24px 28px 8px;
  /* 不要用 scroll-behavior: smooth：跟随滚动每 16ms 拨一次 scrollTop，
     平滑动画会被反复打断重启，WebKit 里表现为整页动画不停 + 用户滚轮被顶回去 */
}

.older {
  margin: 0 auto 14px;
  width: fit-content;
  font-size: 12px;
  color: var(--text-3);
  cursor: pointer;
  user-select: none;
  padding: 4px 10px;
  border-radius: 10px;
}

.older:hover {
  color: var(--text-2);
  background: var(--panel-2);
}

/* ---------- 空态 ---------- */
.welcome {
  max-width: 640px;
  margin: 7vh auto 0;
  text-align: center;
  display: flex;
  flex-direction: column;
  align-items: center;
}

.welcome-title {
  margin: 14px 0 6px;
  font-size: 20px;
  font-weight: 650;
  color: var(--text);
}

.welcome-sub {
  margin: 0 0 22px;
  color: var(--text-3);
  font-size: 13px;
}

.suggestions {
  width: 100%;
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 10px;
  text-align: left;
}

.suggestion {
  cursor: pointer;
  border-radius: var(--radius);
}

.suggestion :deep(.el-card__body) {
  display: flex;
  gap: 8px;
  align-items: flex-start;
  padding: 12px 14px;
  font-size: 13px;
  color: var(--text-2);
}

.suggestion:hover :deep(.el-card__body) {
  color: var(--el-color-primary);
}

.suggestion .ico {
  line-height: 1.4;
  flex: none;
}

/* ---------- 消息 ---------- */

.row {
  display: flex;
  gap: 10px;
  margin-bottom: 18px;
  align-items: flex-start;
}

.row.user {
  justify-content: flex-end;
}

.avatar {
  width: 28px;
  height: 28px;
  flex: 0 0 28px;
  border-radius: 8px;
  display: flex;
  align-items: center;
  justify-content: center;
  font-size: 11px;
  font-weight: 600;
}

.avatar.user {
  background: #e7ebf5;
  color: var(--text-2);
}

.bubble {
  max-width: 74%;
  padding: 10px 14px;
  border-radius: var(--radius);
  background: var(--panel);
  border: 1px solid var(--border);
  box-shadow: var(--shadow);
  line-height: 1.7;
  word-break: break-word;
}

.row.user .bubble {
  background: var(--el-color-primary);
  border-color: var(--el-color-primary);
  color: #fff;
  box-shadow: none;
}

/* 系统提示（如「较早的对话已压缩」）：居中的一行小字，不像任何一方说的话 */
.row.system {
  justify-content: center;
  margin-bottom: 14px;
}

.row.system .bubble {
  max-width: 82%;
  padding: 6px 12px;
  background: transparent;
  border: 1px dashed var(--border);
  box-shadow: none;
  color: var(--text-3);
  font-size: 12px;
  line-height: 1.6;
  text-align: center;
}

.text {
  line-height: 1.7;
  word-break: break-word;
}

.text.plain {
  white-space: pre-wrap;
}

/* ---------- 思考过程 / 工具调用（用 el-collapse，压到「一行小标题」的密度） ---------- */

.reasoning,
.tools {
  margin-bottom: 8px;
  border: none;
}

.reasoning :deep(.el-collapse-item__header),
.tools :deep(.el-collapse-item__header) {
  height: auto;
  min-height: 28px;
  padding: 2px 8px;
  font-size: 12.5px;
  line-height: 1.6;
  color: var(--text-3);
  background: var(--panel-2);
  border: 1px solid var(--border);
  border-radius: 7px;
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
  padding: 6px 2px 2px;
  font-size: 12.5px;
}

.reasoning-body {
  white-space: pre-wrap;
  color: var(--text-2);
  border-left: 2px solid var(--border);
  padding-left: 8px;
}

.tools :deep(.el-collapse-item) {
  margin-bottom: 4px;
}

.tool-ico {
  flex: none;
  margin-right: 5px;
}

.tool-name {
  font-weight: 500;
}

.tool-tag {
  margin-left: 8px;
  transform: scale(0.9);
}

.tool-line {
  display: flex;
  gap: 6px;
  margin-top: 4px;
  align-items: baseline;
  color: var(--text-3);
}

.tool-k {
  flex: none;
}

.tool-line code {
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 12px;
  white-space: pre-wrap;
  word-break: break-all;
  color: var(--text-2);
}

/* ---------- 文件卡片 ---------- */

.files {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin-top: 8px;
}

.files :deep(.file-card) {
  flex: 0 0 calc(50% - 4px);
  max-width: calc(50% - 4px);
}

.caret {
  display: inline-block;
  width: 7px;
  height: 14px;
  background: var(--el-color-primary);
  vertical-align: -2px;
  animation: blink 1s steps(2) infinite;
}

@keyframes blink {
  50% {
    opacity: 0;
  }
}

.err {
  margin-top: 8px;
  padding: 4px 10px;
}

.meta {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  margin-top: 9px;
  padding-top: 7px;
  border-top: 1px dashed var(--border);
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
  padding: 10px 28px 20px;
}

.composer-box {
  background: var(--panel);
  border: 1px solid var(--border);
  border-radius: 12px;
  padding: 8px 12px 8px;
  box-shadow: var(--shadow);
  transition: border-color 0.15s;
}

.composer-box:focus-within {
  border-color: var(--el-color-primary-light-5);
}

/* 输入框自己去边框：外层盒子已经是「输入框」了，再套一层边框会变成双线 */
.composer-input :deep(.el-textarea__inner) {
  border: none;
  box-shadow: none;
  padding: 4px 0 6px;
  background: transparent;
  font-size: 13.5px;
  line-height: 1.7;
}

.composer-actions {
  display: flex;
  align-items: center;
  /* 只剩模型下拉 + 发送按钮，统一靠右 */
  justify-content: flex-end;
  gap: 10px;
  padding-top: 6px;
}

/* 模型选择与发送按钮一起靠右 */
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
  width: 190px;
}

.send-btns {
  display: flex;
  align-items: center;
  gap: 8px;
  flex: none;
}
</style>
