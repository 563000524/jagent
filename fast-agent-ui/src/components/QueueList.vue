<script setup>
/**
 * 待发送队列：生成中把新消息排在这里，这一轮结束后由外层依次发出。
 *
 * <p>纯展示 + 交互，不持有队列数据（队列的真相在外层 GroupView —— 因为「出队」
 * 要跟着 run 的生命周期走，而 run 状态在那里）。这里只把用户的四个动作抛出去：
 * 插队（置顶）、编辑、取消、拖动排序。
 */
import { ref, nextTick } from 'vue'

const props = defineProps({
  items: { type: Array, default: () => [] },
  /** 被用户「停止」打断后暂停：不再自动出队，等用户确认（见外层 paused 注释） */
  paused: { type: Boolean, default: false }
})
const emit = defineEmits(['top', 'edit', 'remove', 'reorder', 'notify', 'resume'])

// ---------- 行内编辑 ----------

const editingId = ref('')
const draft = ref('')
let editBox = null

function setEditBox(el) {
  editBox = el
}

function startEdit(it) {
  editingId.value = it.id
  draft.value = it.text
  nextTick(() => editBox?.focus())
}

/** 保存：空内容不当成编辑（避免把整条改成空白），保留原文并提示 */
function commitEdit() {
  const id = editingId.value
  if (!id) return
  const text = draft.value.trim()
  editingId.value = ''
  if (!text) {
    emit('notify', '内容为空，已保留原文')
    return
  }
  emit('edit', { id, text })
}

function cancelEdit() {
  editingId.value = ''
}

// ---------- 拖动排序 ----------
// 用鼠标事件而不是 HTML5 拖放：WebKit（桌面壳）里 draggable + dataTransfer 不稳定，
// 而 mousedown/mousemove/mouseup 一定可用。

const listRef = ref(null)
const dragId = ref('')
/** 拖动时要插入的位置（0..n），用于画插入指示线 */
const dropIndex = ref(-1)
let dragging = false

/** 由鼠标 Y 坐标算出「应该插到第几个位置」：取每行中线做分界 */
function indexAt(clientY) {
  const root = listRef.value
  if (!root) return 0
  const rows = Array.from(root.querySelectorAll('.q-row'))
  for (let i = 0; i < rows.length; i++) {
    const r = rows[i].getBoundingClientRect()
    if (clientY < r.top + r.height / 2) return i
  }
  return rows.length
}

function onHandleDown(e, it) {
  if (editingId.value) return
  e.preventDefault()
  dragId.value = it.id
  dropIndex.value = props.items.findIndex((x) => x.id === it.id)
  dragging = true
  window.addEventListener('mousemove', onMove)
  window.addEventListener('mouseup', onUp)
}

function onMove(e) {
  if (!dragging) return
  dropIndex.value = indexAt(e.clientY)
}

function onUp() {
  if (!dragging) return
  dragging = false
  window.removeEventListener('mousemove', onMove)
  window.removeEventListener('mouseup', onUp)
  const from = props.items.findIndex((x) => x.id === dragId.value)
  let to = dropIndex.value
  // 插入位置是「移除前」的坐标系：向下拖时要减一
  if (from >= 0 && to > from) to -= 1
  if (from >= 0 && to >= 0 && to !== from) emit('reorder', { from, to })
  dragId.value = ''
  dropIndex.value = -1
}
</script>

<template>
  <div v-if="items.length" class="queue">
    <div class="queue-head">
      <span class="q-title" :class="{ paused }">
        {{ paused ? '排队已暂停' : `排队中 ${items.length} 条` }}
      </span>
      <el-button v-if="paused" text size="small" type="primary" @click="emit('resume')">
        继续发送
      </el-button>
      <span class="q-tip">
        {{ paused ? '（上一轮被你停止了，确认后再往下发）' : '这一轮结束后自动依次发出' }}
      </span>
    </div>

    <div ref="listRef" class="queue-list">
      <div
        v-for="(it, i) in items"
        :key="it.id"
        class="q-row"
        :class="{ dragging: dragId === it.id, 'drop-before': dropIndex === i && dragId && dragId !== it.id }"
      >
        <span class="q-handle" title="按住拖动调整顺序" @mousedown="onHandleDown($event, it)"></span>

        <template v-if="editingId === it.id">
          <el-input
            :ref="setEditBox"
            v-model="draft"
            size="small"
            class="q-edit"
            @keydown.enter.exact.prevent="commitEdit"
            @keydown.esc.prevent="cancelEdit"
          />
          <el-button text size="small" type="primary" title="保存（Enter）" @click="commitEdit">
            ✓
          </el-button>
          <el-button text size="small" title="取消（Esc）" @click="cancelEdit">✕</el-button>
        </template>

        <template v-else>
          <el-tag v-if="i === 0" size="small" class="q-next" title="下一条就发它">下一条</el-tag>
          <span class="q-text" :title="it.text" @click="startEdit(it)">{{ it.text }}</span>
          <span class="q-acts">
            <el-button
              v-if="i > 0"
              text
              size="small"
              title="插队：排到最前面，下一条就发它"
              @click="emit('top', it.id)"
            >
              ⇤
            </el-button>
            <el-button text size="small" title="编辑" @click="startEdit(it)">✎</el-button>
            <el-button text size="small" type="danger" title="取消这条" @click="emit('remove', it.id)">
              ✕
            </el-button>
          </span>
        </template>
      </div>
    </div>
  </div>
</template>

<style scoped>
.queue {
  margin-bottom: 8px;
  background: var(--panel);
  border: 1px solid var(--border);
  border-radius: 12px;
  padding: 8px 10px 6px;
  box-shadow: var(--shadow);
}

.queue-head {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 0 2px 6px;
}

.q-title {
  font-size: 11.5px;
  font-weight: 600;
  color: var(--text-2);
}

.q-title.paused {
  color: var(--el-color-danger);
}

.q-tip {
  font-size: 11px;
  color: var(--text-3);
}

.queue-list {
  display: flex;
  flex-direction: column;
}

.q-row {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 5px 4px;
  border-top: 1px solid var(--border);
  font-size: 13px;
  color: var(--text);
}

.q-row.dragging {
  opacity: 0.45;
}

/* 插入指示线：拖动时显示落点 */
.q-row.drop-before {
  box-shadow: inset 0 2px 0 0 var(--el-color-primary);
}

/* 拖动手柄：纯 CSS 画点阵，不依赖字体里有没有 ⠿ */
.q-handle {
  flex: none;
  width: 10px;
  height: 15px;
  cursor: grab;
  opacity: 0.45;
  background-image: radial-gradient(currentColor 1.1px, transparent 1.3px);
  background-size: 5px 5px;
}

.q-handle:hover {
  opacity: 0.85;
}

.q-next {
  flex: none;
}

.q-text {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  cursor: text;
}

.q-edit {
  flex: 1;
  min-width: 0;
}

.q-acts {
  flex: none;
  display: flex;
  align-items: center;
  gap: 0;
}
</style>
