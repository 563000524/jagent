<script setup>
/**
 * 人机确认表单：替换聊天输入框原地显示（WorkBuddy 同款），不再用弹框。
 * 两种模式：ask_user 表单（单选/多选/文本）、工具授权（允许/拒绝/改参数）。
 * 提交走 api.sendConfirm，后端按 threadId + replyId 恢复同一轮。
 */
import { api } from '../api/bridge'
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'

const props = defineProps({
  /** { replyId, toolCalls:[{id,name,input}], answered, decisions } */
  confirm: { type: Object, required: true },
  /** 关键：threadId 在外层，提交时必须用它定位待确认请求 */
  threadId: { type: String, default: '' },
  readonly: { type: Boolean, default: false },
  groupId: { type: String, default: '' },
  sessionId: { type: String, default: '' },
  modelId: { type: String, default: '' }
})
const emit = defineEmits(['close', 'done'])

const busy = ref(false)
const answers = reactive({})   // questionId -> choice / string[]

const call = computed(() => {
  const calls = props.confirm.toolCalls || []
  if (calls.length) return calls[0]
  // 历史快照里 toolCalls 偶尔会为空（确认结果早于请求落盘、或旧数据）。
  // decisions 里保留着题目和参数，反推出一个等价的 ask_user 调用，
  // 否则只读弹窗只会显示「模型请求执行工具 {} / 拒绝」。
  const decisions = props.confirm.decisions || {}
  const id = Object.keys(decisions)[0]
  const args = id ? decisions[id]?.editedArgs : null
  if (args && (args.questions || args.answers)) {
    return { id, name: 'ask_user', input: args }
  }
  return {}
})
const input = computed(() => call.value.input || {})
const isAskUser = computed(() => call.value.name === 'ask_user')
const questions = computed(() => {
  if (!isAskUser.value) return []
  const raw = input.value.questions
  if (Array.isArray(raw)) return raw
  try { return typeof raw === 'string' ? JSON.parse(raw) : [] } catch { return [] }
})

watch(questions, (qs) => {
  for (const q of qs) {
    if (!(q.id in answers)) {
      answers[q.id] = q.type === 'multiple' ? [] : ''
    }
  }
}, { immediate: true })

const saved = computed(() => {
  const d = props.confirm.decisions || {}
  return d[call.value.id] || d[''] || {}
})

function questionValue(q) {
  const d = saved.value
  if (!d || !d.editedArgs) return undefined
  try {
    const arr = JSON.parse(d.editedArgs.answers || '[]')
    return arr.find(x => x.id === q.id)?.value
  } catch { return undefined }
}

function setChoice(q, option) {
  if (q.type === 'multiple') {
    const list = answers[q.id] || []
    const i = list.indexOf(option)
    if (i >= 0) list.splice(i, 1); else list.push(option)
    answers[q.id] = list
  } else {
    answers[q.id] = answers[q.id] === option ? '' : option
  }
}

function buildAnswers(skipIds = []) {
  return questions.value.map(q => ({
    id: q.id,
    question: q.question,
    value: skipIds.includes(q.id) ? null : (answers[q.id] ?? null),
    skipped: skipIds.includes(q.id)
  }))
}

async function submit(approved, editedArgs = null, reason = '') {
  busy.value = true
  try {
    const decisions = {}
    decisions[call.value.id] = { approved, reason }
    if (editedArgs) decisions[call.value.id].editedArgs = editedArgs
    const tid = props.threadId || props.confirm.threadId || ''
    await api.sendConfirm({
      groupId: props.groupId,
      sessionId: props.sessionId,
      threadId: tid,
      replyId: props.confirm.replyId,
      modelId: props.modelId || '',
      decisions
    })
    emit('done', { replyId: props.confirm.replyId, threadId: tid })
  } catch (e) {
    ElMessage.error('提交失败：' + (e?.message || e))
  } finally {
    busy.value = false
  }
}

async function onFormSubmit(skip = false) {
  if (props.readonly) return
  if (!props.threadId && !props.confirm.threadId) {
    ElMessage.error('无法确定本轮 threadId，请刷新后重试')
    return
  }
  const skipIds = skip ? questions.value.filter(q => !answers[q.id] || (Array.isArray(answers[q.id]) && !answers[q.id].length)).map(q => q.id) : []
  const payload = buildAnswers(skipIds)
  await submit(true, { ...input.value, answers: JSON.stringify(payload) })
}

async function onAllow() {
  await submit(true)
}

async function onDeny() {
  await submit(false, null, '用户拒绝执行该工具')
}

function onEditArgs() {
  const text = prompt('修改工具参数（JSON），留空则按原参数执行：', JSON.stringify(input.value, null, 2))
  if (text === null) return
  if (!text.trim()) return onAllow()
  try {
    const obj = JSON.parse(text)
    submit(true, obj)
  } catch (e) {
    ElMessage.error('不是合法 JSON')
  }
}

function readable(v) {
  return typeof v === 'string' ? v : JSON.stringify(v, null, 2)
}

/** 只读快照里展示用户答案：数组用顿号拼接，不要 JSON.stringify（方括号/引号会显示成方框乱码） */
function formatAnswer(v) {
  if (v === null || v === undefined || v === '') return '（跳过）'
  if (Array.isArray(v)) return v.length ? v.map(String).join('、') : '（未选）'
  return String(v)
}
</script>

<template>
  <div class="confirm-panel">
    <div class="confirm-head">
      <span class="confirm-icon">?</span>
      <span class="confirm-title">
        {{ readonly ? (isAskUser ? '已回答的问题' : '已处理的工具请求') : (isAskUser ? '请回答以下问题' : '工具执行确认') }}
      </span>
      <button class="confirm-x" type="button" title="关闭" @click="emit('close')">×</button>
    </div>

    <div v-if="isAskUser" class="confirm-body">
      <div v-for="q in questions" :key="q.id" class="q">
        <div class="q-title">{{ q.question }}</div>
        <template v-if="readonly">
          <div class="snapshot">{{ formatAnswer(questionValue(q)) }}</div>
        </template>
        <template v-else-if="q.type === 'single'">
          <div class="opts">
            <button
              v-for="o in q.options || []" :key="o" type="button"
              class="opt" :class="{ on: answers[q.id] === o }"
              @click="setChoice(q, o)"
            >{{ o }}</button>
          </div>
        </template>
        <template v-else-if="q.type === 'multiple'">
          <div class="opts">
            <button
              v-for="o in q.options || []" :key="o" type="button"
              class="opt" :class="{ on: (answers[q.id] || []).includes(o) }"
              @click="setChoice(q, o)"
            >{{ o }}</button>
          </div>
        </template>
        <template v-else>
          <el-input v-model="answers[q.id]" type="textarea" :rows="2"
                    :placeholder="q.placeholder || '请输入'" size="small" />
        </template>
      </div>
    </div>

    <div v-else class="confirm-body">
      <p class="auth-tip">模型请求执行工具 <b>{{ call.name }}</b>：</p>
      <pre class="args">{{ readable(input) }}</pre>
      <p v-if="readonly" class="snapshot">已处理：{{ saved.approved ? '允许' : '拒绝' }}</p>
    </div>

    <div v-if="!readonly" class="confirm-foot">
      <template v-if="isAskUser">
        <el-button size="small" :loading="busy" @click="onFormSubmit(true)">跳过未填项</el-button>
        <el-button size="small" type="primary" :loading="busy" @click="onFormSubmit(false)">提交答案</el-button>
      </template>
      <template v-else>
        <el-button size="small" :loading="busy" @click="onDeny">拒绝</el-button>
        <el-button size="small" :loading="busy" @click="onEditArgs">改参数</el-button>
        <el-button size="small" type="primary" :loading="busy" @click="onAllow">允许</el-button>
      </template>
    </div>
  </div>
</template>

<style scoped>
.confirm-panel {
  border: 1px solid var(--border, #e5e7eb);
  border-radius: 14px;
  background: var(--panel, #fff);
  padding: 14px 16px 12px;
  box-shadow: 0 4px 20px rgba(0, 0, 0, 0.06);
}
.confirm-head { display: flex; align-items: center; gap: 9px; margin-bottom: 10px; }
.confirm-icon {
  width: 22px; height: 22px; flex: none; border-radius: 50%;
  display: inline-flex; align-items: center; justify-content: center;
  background: var(--primary, #409eff); color: #fff; font-size: 14px; font-weight: 700;
}
.confirm-title { font-size: 14px; font-weight: 600; flex: 1; }
.confirm-x { border: none; background: transparent; font-size: 18px; color: var(--text-3, #9ca3af); cursor: pointer; }
.confirm-body { display: flex; flex-direction: column; gap: 12px; max-height: 340px; overflow-y: auto; }
.q-title { font-size: 13.5px; font-weight: 600; margin-bottom: 6px; }
.opts { display: flex; flex-wrap: wrap; gap: 8px; }
.opt {
  border: 1px solid var(--border, #d1d5db); background: var(--bg-2, #f9fafb);
  color: var(--text, #374151); border-radius: 8px; padding: 6px 12px;
  font-size: 13px; cursor: pointer; transition: all 0.12s;
}
.opt:hover { border-color: var(--primary, #409eff); }
.opt.on { background: var(--primary, #409eff); border-color: var(--primary, #409eff); color: #fff; }
.snapshot {
  font-size: 13px; color: var(--text-2, #4b5563);
  background: var(--bg-2, #f3f4f6); padding: 6px 9px; border-radius: 6px;
}
.auth-tip { font-size: 13px; margin: 0; }
.args {
  max-height: 150px; overflow: auto; margin: 0;
  background: var(--bg-2, #f3f4f6); padding: 9px; border-radius: 6px; font-size: 12px;
}
.confirm-foot { display: flex; justify-content: flex-end; gap: 8px; padding-top: 12px; }
</style>
