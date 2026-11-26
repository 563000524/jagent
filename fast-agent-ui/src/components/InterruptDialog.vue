<script setup>
import { computed, nextTick, onBeforeUnmount, reactive, ref, watch } from 'vue'

/**
 * 人机交互**内嵌表单**：工具授权确认 / agent 主动提问。
 *
 * 不是弹窗 —— 它贴在输入框上方，不遮罩、不抢焦点，消息区照常能滚能看，
 * 只是这一轮「没结束」（后端在等 resume），所以卡片会一直挂到用户处理完。
 * 挂载点见 `ChatPanel.vue` 的 `<slot name="interrupt" />`。
 *
 * 数据来自 AgentScope 原生 `REQUIRE_USER_CONFIRM` 事件（后端拆成一条工具调用一条，
 * 同时存进状态快照，刷新页面后能恢复）。事件自带 `toolCalls[0]`：
 *
 *  - 普通工具授权：只有「允许 / 拒绝」；
 *  - 工具名是 `ask_user` 时按工具参数 `questions` 渲染**一题一页**的表单：
 *    单选（single）/ 多选（multiple）/ 自由输入（text），可带「其他补充」。
 *
 * 提交契约（父组件把结果作为 resume 发回后端）：
 *  - 允许：`{approved:true}`；
 *  - 提问：`{approved:true, editedArgs:{...原始参数, answers:"[...]"}}`
 *    （editedArgs 是**整份替换**工具参数，所以必须把原始 questions 一并带上）；
 *  - 拒绝 / 跳过：提问走上面的 resolved 通道（把已答的部分 + `skipped` 标记交给模型自行判断）；
 *    授权走 `status:'cancelled'`，核心层会当成「用户拒绝」。
 *  后端据此重建 ToolUseBlock 放进 ConfirmResult，核心层从挂起处继续。
 */
const props = defineProps({
  interrupt: { type: Object, required: true },
  /** 提交中：按钮禁用，避免连点发出两次 resume */
  busy: { type: Boolean, default: false },
  /** 本条在「一批中断」里的序号，仅用于显示（多条时逐条问，答完一起提交） */
  step: { type: Number, default: 1 },
  total: { type: Number, default: 1 }
})

const emit = defineEmits(['submit'])

/** 原生事件里一条中断对应一个 ToolUseBlock：名字与参数都从它身上取 */
const toolCall = computed(() => props.interrupt?.toolCalls?.[0] || {})
const toolName = computed(() => String(toolCall.value.name || '工具'))

/** input 通常是 map；兼容模型只给了 content（JSON 字符串）的情况 */
function parseToolInput(call) {
  const v = call?.input
  if (v && typeof v === 'object' && !Array.isArray(v)) return v
  const raw = typeof v === 'string' ? v : call?.content
  if (typeof raw === 'string') {
    try {
      const parsed = JSON.parse(raw)
      if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) return parsed
    } catch {
      /* 不是合法 JSON 就当没有参数 */
    }
  }
  return {}
}

const toolInput = computed(() => parseToolInput(toolCall.value))

/** 单选 / 多选以外的自由输入 */
const CUSTOM_KEY = '__custom__'

const questions = computed(() => parseQuestions(toolInput.value))
const isAsk = computed(() => toolName.value === 'ask_user' && questions.value.length > 0)

/**
 * 把 questions 规整成统一形状。
 *
 * options 只认字符串，但模型偶尔会给 `[{label:"Windows"}]` 这种对象 —— 那样 `String(o)`
 * 会渲染成 "[object Object]"，界面上等于乱码。这里统一取第一个像人话的字段，取不到就丢掉。
 */
function parseQuestions(input) {
  let raw = input?.questions
  if (typeof raw === 'string') {
    try {
      raw = JSON.parse(raw)
    } catch {
      return []
    }
  }
  if (!Array.isArray(raw)) return []
  return raw
    .map((item, i) => {
      if (!item || typeof item !== 'object') return null
      const type = String(item.type || 'text').toLowerCase()
      return {
        id: String(item.id || `q${i + 1}`),
        question: String(item.question || item.label || `问题 ${i + 1}`),
        type: ['single', 'multiple', 'text'].includes(type) ? type : 'text',
        options: toOptionTexts(item.options),
        allowCustom: !!item.allowCustom,
        placeholder: String(item.placeholder || ''),
        required: item.required !== false
      }
    })
    .filter(Boolean)
}

function toOptionTexts(raw) {
  if (!Array.isArray(raw)) return []
  return raw
    .map((o) => {
      if (o == null) return ''
      if (typeof o === 'object') return String(o.label ?? o.text ?? o.value ?? o.name ?? '')
      return String(o)
    })
    .map((s) => s.trim())
    .filter(Boolean)
}

// ---------- 一题一页 ----------

/** 当前页 = 题目下标 */
const active = ref(0)
const current = computed(() => questions.value[active.value] || null)
/** 当前题的作答槽 */
const cur = computed(() => (current.value ? answers[current.value.id] : null))

/** id -> { choice, custom, customText }；choice 对 multiple 是数组 */
const answers = reactive({})
const error = ref('')

/** 单选点击后延迟一点再翻页，让用户看得见自己选中的是哪一项 */
let advanceTimer = 0
const customEl = ref(null)

function reset() {
  clearTimeout(advanceTimer)
  Object.keys(answers).forEach((k) => delete answers[k])
  for (const q of questions.value) {
    answers[q.id] = { choice: q.type === 'multiple' ? [] : '', custom: false, customText: '' }
  }
  active.value = 0
  error.value = ''
}

watch(() => props.interrupt, reset, { immediate: true })
onBeforeUnmount(() => clearTimeout(advanceTimer))

/** 点选项：single 选中后自动翻页，multiple 只切换 */
function pick(q, opt) {
  const a = answers[q.id]
  if (!a) return
  error.value = ''
  if (q.type === 'multiple') {
    const idx = a.choice.indexOf(opt)
    if (idx >= 0) a.choice.splice(idx, 1)
    else a.choice.push(opt)
    return
  }
  a.custom = false
  a.customText = ''
  a.choice = opt
  autoAdvance(q)
}

/** 点「其他补充…」：切到自由输入并聚焦 */
function pickCustom(q) {
  const a = answers[q.id]
  if (!a) return
  error.value = ''
  if (q.type === 'multiple') {
    a.custom = !a.custom
  } else {
    a.choice = CUSTOM_KEY
    a.custom = true
  }
  if (a.custom) nextTick(() => customEl.value?.focus())
}

function autoAdvance(q) {
  if (q.type !== 'single') return
  if (active.value >= questions.value.length - 1) return
  // 已经全答完了就别自动走 —— 让用户自己确认后提交
  if (allAnswered.value) return
  clearTimeout(advanceTimer)
  advanceTimer = setTimeout(() => {
    if (props.busy) return
    go(active.value + 1)
  }, 180)
}

/** 把某项答案规整成给模型的形状；未作答返回 null */
function valueOf(q) {
  const a = answers[q.id]
  if (!a) return null
  if (q.type === 'text') {
    const t = a.customText.trim()
    return t || null
  }
  if (q.type === 'multiple') {
    const list = [...a.choice.filter((v) => v !== CUSTOM_KEY)]
    if (a.custom && a.customText.trim()) list.push(a.customText.trim())
    return list.length ? list : null
  }
  if (a.custom) {
    const t = a.customText.trim()
    return t || null
  }
  const t = String(a.choice || '').trim()
  return t === CUSTOM_KEY ? null : t || null
}

/** 该项是否已作答 */
function answered(q) {
  return valueOf(q) != null
}

const allAnswered = computed(() => questions.value.every((q) => !q.required || answered(q)))

/** 该选项是否选中（single 用 choice，multiple 用数组） */
function isPicked(q, opt) {
  const a = answers[q.id]
  if (!a) return false
  return q.type === 'multiple' ? a.choice.includes(opt) : a.choice === opt
}

/** 自由输入那行是否处于「已启用」态 */
function customOn(q) {
  return !!answers[q.id]?.custom
}

function go(i) {
  if (i < 0 || i >= questions.value.length) return
  clearTimeout(advanceTimer)
  active.value = i
  error.value = ''
}

/** 只校验当前这一题；通过返回 true */
function checkCurrent() {
  const q = current.value
  if (!q) return true
  if (q.required && !answered(q)) {
    error.value = `「${q.question}」还没有作答`
    return false
  }
  error.value = ''
  return true
}

function next() {
  if (!checkCurrent()) return
  if (active.value < questions.value.length - 1) {
    go(active.value + 1)
    return
  }
  submitAll()
}

function submitAll() {
  // 允许分页里跳着填，所以提交时兜底把全部必填再查一遍，缺哪个就跳回哪一页
  const missing = questions.value.findIndex((q) => q.required && !answered(q))
  if (missing >= 0) {
    go(missing)
    error.value = `「${questions.value[missing].question}」还没有作答`
    return
  }
  sendAnswers(collect(false))
}

/**
 * 跳过：不问的题交给模型自行判断。
 *
 * 走 resolved（工具照常执行）而不是 cancelled —— 这样已答的部分能带给模型，
 * 没答的用 `skipped` 标记出来，它自己按最合理的默认往下做。
 */
function skipAsk() {
  sendAnswers(collect(true))
}

function collect(withSkipped) {
  const out = []
  for (const q of questions.value) {
    const value = valueOf(q)
    if (value == null) {
      if (withSkipped) out.push({ id: q.id, question: q.question, value: null, skipped: true })
      continue
    }
    out.push({ id: q.id, question: q.question, value })
  }
  return out
}

function sendAnswers(list) {
  emit('submit', {
    interruptId: props.interrupt.id,
    status: 'resolved',
    payload: {
      approved: true,
      // 整份替换：原始 questions 必须原样带回去
      editedArgs: { ...toolInput.value, answers: JSON.stringify(list) }
    }
  })
}

function allow() {
  if (isAsk.value) submitAll()
  else
    emit('submit', {
      interruptId: props.interrupt.id,
      status: 'resolved',
      payload: { approved: true }
    })
}

/** 授权：请求核心层把这次工具调用当成「用户拒绝」 */
function reject() {
  emit('submit', {
    interruptId: props.interrupt.id,
    status: 'cancelled',
    payload: { approved: false }
  })
}

/** 右上角 ✕：授权 = 拒绝；提问 = 跳过（模型自行判断） */
function closeOrSkip() {
  if (isAsk.value) skipAsk()
  else reject()
}

/** 底部主按钮：不是最后一题就是「下一步」，最后一题才提交 */
const primaryLabel = computed(() => {
  if (!isAsk.value) return '允许执行'
  return active.value < questions.value.length - 1 ? '下一步' : '提交并继续'
})

function primaryClick() {
  if (props.busy) return
  if (isAsk.value) next()
  else allow()
}

function footAction() {
  if (props.busy) return
  if (isAsk.value) skipAsk()
  else reject()
}

/** 工具参数预览：太长就截断，避免撑爆卡片 */
const inputPreview = computed(() => {
  try {
    const text = JSON.stringify(toolInput.value, null, 2)
    return text.length > 900 ? text.slice(0, 900) + '\n…（已截断）' : text
  } catch {
    return String(toolInput.value)
  }
})

/** 题型提示 */
const typeHint = computed(() => {
  const q = current.value
  if (!q) return ''
  if (q.type === 'multiple') return '可多选'
  if (q.type === 'text') return '请填写'
  return ''
})
</script>

<template>
  <div class="ask-card">
    <header class="card-head">
      <div class="head-title">
        <span v-if="total > 1" class="batch">待处理 {{ step }}/{{ total }}</span>
        <template v-if="isAsk">
          <span class="q-text">{{ current?.question || '需要你补充信息' }}</span>
          <span v-if="typeHint" class="tag">{{ typeHint }}</span>
        </template>
        <template v-else>
          <span class="q-text">允许执行工具</span>
          <code class="tool-name">{{ toolName }}</code>
        </template>
      </div>

      <div class="head-nav">
        <template v-if="isAsk && questions.length > 1">
          <button
            type="button"
            class="nav"
            :disabled="busy || active === 0"
            title="上一题"
            @click="go(active - 1)"
          >
            ‹
          </button>
          <span class="page">{{ active + 1 }}/{{ questions.length }}</span>
          <button
            type="button"
            class="nav"
            :disabled="busy || active >= questions.length - 1"
            title="下一题"
            @click="go(active + 1)"
          >
            ›
          </button>
        </template>
        <button
          type="button"
          class="close"
          :disabled="busy"
          :title="isAsk ? '跳过，交给模型自行判断' : '拒绝（模型会收到「用户拒绝」）'"
          @click="closeOrSkip"
        >
          ✕
        </button>
      </div>
    </header>

    <div class="card-body">
      <!-- 授权确认：只展示参数 -->
      <template v-if="!isAsk">
        <p class="msg">
          执行前需要你确认。拒绝不等于报错 —— 它会收到「用户拒绝」并自行换方案，你也可以随后直接告诉它该怎么做。
        </p>
        <pre class="args">{{ inputPreview }}</pre>
      </template>

      <!-- 提问：只渲染当前这一题 -->
      <template v-else-if="current && cur">
        <button
          v-for="(opt, i) in current.options"
          :key="opt"
          type="button"
          class="opt"
          :class="{ on: isPicked(current, opt) }"
          @click="pick(current, opt)"
        >
          <span class="no">{{ isPicked(current, opt) ? '✓' : i + 1 }}</span>
          <span class="opt-text">{{ opt }}</span>
          <span class="arrow">→</span>
        </button>

        <!-- 自由输入：text 题直接可填；选项题要点「其他补充…」才展开 -->
        <button
          v-if="current.type !== 'text' && current.allowCustom"
          type="button"
          class="opt custom"
          :class="{ on: customOn(current) }"
          @click="pickCustom(current)"
        >
          <span class="no pencil">
            <svg viewBox="0 0 24 24" width="12" height="12" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round">
              <path d="M12 20h9" />
              <path d="M16.5 3.5a2.1 2.1 0 0 1 3 3L7 19l-4 1 1-4Z" />
            </svg>
          </span>
          <span class="opt-text">{{ customOn(current) ? '其他补充' : '其他补充…' }}</span>
          <span class="arrow">→</span>
        </button>

        <input
          v-if="current.type === 'text' || customOn(current)"
          ref="customEl"
          class="custom-input"
          type="text"
          v-model="cur.customText"
          :placeholder="current.placeholder || '请输入'"
          @keydown.enter.prevent="next"
        />
      </template>

      <p v-if="error" class="err">{{ error }}</p>
    </div>

    <footer class="card-foot">
      <button type="button" class="skip" :disabled="busy" :title="isAsk ? '不答了，交给模型自行判断（已填的会一起带给它）' : '拒绝（模型会收到「用户拒绝」）'" @click="footAction">
        {{ isAsk ? '跳过' : '拒绝' }}
      </button>
      <button type="button" class="primary" :disabled="busy" @click="primaryClick">
        {{ busy ? '提交中…' : primaryLabel }}
      </button>
    </footer>
  </div>
</template>

<style scoped>
/*
 * 内嵌卡片（不是浮层）：贴在输入框上方，跟聊天区同宽。
 * 去掉遮罩后用户可以照常滚动看历史 —— 这一轮只是「停在等你答复」。
 */
.ask-card {
  background: var(--panel);
  border: 1px solid var(--border);
  border-radius: 14px;
  box-shadow: var(--shadow);
  padding: 12px 14px 10px;
  margin-bottom: 10px;
}

.card-head {
  display: flex;
  align-items: flex-start;
  gap: 10px;
}

.head-title {
  flex: 1;
  min-width: 0;
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  padding-top: 2px;
}

.q-text {
  font-size: 14px;
  font-weight: 600;
  color: var(--text);
  line-height: 1.5;
}

.tool-name {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--primary);
  background: var(--primary-soft);
  border-radius: 6px;
  padding: 2px 7px;
}

.tag {
  flex: none;
  font-size: 11px;
  color: #0f7a52;
  background: #e8f6ef;
  border-radius: 6px;
  padding: 2px 7px;
}

.batch {
  flex: none;
  font-size: 11px;
  color: var(--text-2);
  background: var(--panel-2);
  border: 1px solid var(--border);
  border-radius: 6px;
  padding: 1px 6px;
}

.head-nav {
  flex: none;
  display: flex;
  align-items: center;
  gap: 2px;
}

.nav,
.close {
  width: 26px;
  height: 26px;
  padding: 0;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 14px;
  line-height: 1;
  color: var(--text-2);
  background: transparent;
  border-color: transparent;
  border-radius: 7px;
}

.nav:hover:not(:disabled),
.close:hover:not(:disabled) {
  background: var(--panel-2);
  border-color: transparent;
  color: var(--text);
}

.nav:disabled {
  opacity: 0.35;
}

.page {
  min-width: 32px;
  text-align: center;
  font-size: 12px;
  color: var(--text-2);
  font-variant-numeric: tabular-nums;
}

.card-body {
  padding: 8px 0 2px;
}

.msg {
  margin: 0 0 8px;
  font-size: 12.5px;
  line-height: 1.65;
  color: var(--text-2);
}

.args {
  margin: 0;
  padding: 9px 11px;
  font-size: 11.5px;
  line-height: 1.6;
  color: var(--text-2);
  background: var(--panel-2);
  border: 1px solid var(--border);
  border-radius: 8px;
  max-height: 210px;
  overflow: auto;
  white-space: pre-wrap;
  word-break: break-all;
}

/*
 * 选项行：序号 + 文字 + 右箭头。
 * 别给这里的 input 加宽度 —— 全局 input{width:100%} 会把同一行的文字挤没，
 * 已在 style.css 里针对 radio/checkbox 覆盖掉（这里用 button 更省事）。
 */
.opt {
  display: flex;
  align-items: center;
  gap: 10px;
  width: 100%;
  box-sizing: border-box;
  padding: 8px 10px;
  margin-top: 4px;
  font-size: 13.5px;
  font-weight: 400;
  text-align: left;
  color: var(--text-2);
  background: transparent;
  border: 1px solid transparent;
  border-radius: 10px;
}

.opt:hover {
  background: var(--panel-2);
  border-color: transparent;
  color: var(--text);
}

.opt.on {
  color: var(--text);
  background: var(--panel-2);
  border-color: var(--border);
}

.no {
  flex: none;
  width: 20px;
  height: 20px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 11.5px;
  color: var(--text-2);
  background: var(--panel-2);
  border-radius: 6px;
  font-variant-numeric: tabular-nums;
}

.opt.on .no {
  color: var(--primary);
  background: var(--primary-soft);
  font-weight: 600;
}

.opt.custom .no {
  background: transparent;
  color: var(--text-3);
}

.opt-text {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.arrow {
  flex: none;
  color: var(--text-3);
  opacity: 0;
  transition: opacity 0.12s;
}

.opt:hover .arrow,
.opt.on .arrow {
  opacity: 1;
}

.custom-input {
  margin-top: 6px;
  width: 100%;
  box-sizing: border-box;
  padding: 8px 10px;
  font-size: 13px;
  color: var(--text);
  background: var(--panel-2);
  border: 1px solid var(--border);
  border-radius: 8px;
  outline: none;
}

.custom-input:focus {
  border-color: var(--primary);
}

.err {
  margin: 8px 0 0;
  font-size: 12px;
  color: var(--danger);
}

.card-foot {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 8px;
  padding-top: 10px;
}

.skip {
  padding: 6px 16px;
  font-size: 13px;
  color: var(--text-2);
  background: var(--panel-2);
  border-color: transparent;
  border-radius: 999px;
}

.skip:hover:not(:disabled) {
  background: #eceff5;
  border-color: transparent;
  color: var(--text);
}

.card-foot .primary {
  border-radius: 999px;
  padding: 6px 18px;
}
</style>
