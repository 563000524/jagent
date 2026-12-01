<script setup>
import { onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { api } from '../../api/bridge'

const emit = defineEmits(['dirty'])

const loading = ref(true)
const busy = ref(false)
const groups = ref([])
/** name -> 是否启用 */
const on = reactive({})

async function load() {
  loading.value = true
  try {
    const data = await api.listTools()
    groups.value = data.groups || []
    for (const g of groups.value) {
      for (const t of g.tools) {
        on[t.name] = !!t.enabled
      }
    }
  } catch (e) {
    ElMessage.error(String(e?.message || e))
  } finally {
    loading.value = false
  }
}

function implementedCount() {
  return groups.value.reduce((n, g) => n + g.tools.filter((t) => t.implemented).length, 0)
}

function enabledCount() {
  return groups.value.reduce(
    (n, g) => n + g.tools.filter((t) => t.implemented && on[t.name]).length,
    0
  )
}

/** 开关变动即保存（后端会立即重建 agent，无需等会话切换） */
async function onToggle() {
  emit('dirty', true)
  busy.value = true
  try {
    const enabled = []
    for (const g of groups.value) {
      for (const t of g.tools) {
        if (t.implemented && on[t.name]) enabled.push(t.name)
      }
    }
    const allNames = groups.value.flatMap((g) => g.tools.map((t) => t.name))
    await api.saveTools(enabled, allNames)
    emit('dirty', false)
  } catch (e) {
    ElMessage.error('保存失败：' + (e?.message || e))
  } finally {
    busy.value = false
  }
}

onMounted(load)
</script>

<template>
  <div v-loading="loading" class="wrap">
    <template v-if="!loading">
      <div class="hint">
        已启用 <b>{{ enabledCount() }}</b> / {{ implementedCount() }} 个工具。
        关闭的工具不会注册给模型，也就不会出现在提示词与工具列表里。
        保存后对<b>新会话</b>生效（已打开的会话切一下分组再切回来即可重建）。
      </div>

      <div v-for="g in groups" :key="g.key" class="group">
        <div class="group-head">
          <span class="group-title">{{ g.label }}</span>
          <span class="group-count">
            {{ g.tools.filter((t) => t.implemented && on[t.name]).length }} /
            {{ g.tools.filter((t) => t.implemented).length }}
          </span>
        </div>
        <div class="cards">
          <div v-for="t in g.tools" :key="t.name" class="card" :class="{ off: !t.implemented }">
            <div class="card-top">
              <span class="wb">{{ t.name }}</span>
              <el-switch
                v-model="on[t.name]"
                :disabled="!t.implemented"
                size="small"
                @change="onToggle"
              />
            </div>
            <div class="cn">{{ t.label }}</div>
            <div class="desc">{{ t.desc }}</div>
          </div>
        </div>
      </div>
    </template>
  </div>
</template>

<style scoped>
.wrap {
  display: flex;
  flex-direction: column;
  gap: 10px;
  min-height: 120px;
}

.hint {
  font-size: 12.5px;
  line-height: 1.7;
  color: var(--text-3);
}

.group { margin-bottom: 20px; }
.group-head {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 10px;
  padding-bottom: 6px;
  border-bottom: 1px solid var(--border, #e5e7eb);
}
.group-title { font-weight: 600; font-size: 13.5px; }
.group-count { font-size: 12px; color: var(--text-3); }

.cards {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(180px, 1fr));
  gap: 8px;
}
.card {
  position: relative;
  border: 1px solid var(--border, #e5e7eb);
  border-radius: 8px;
  padding: 9px 10px;
  background: var(--panel, #fff);
  transition: border-color 0.15s, box-shadow 0.15s;
}
.card:hover { border-color: var(--accent, #409eff); box-shadow: 0 2px 8px rgba(0,0,0,0.05); }
.card.off { opacity: 0.55; }
.card-top { display: flex; align-items: center; justify-content: space-between; gap: 6px; margin-bottom: 3px; }
.wb { font-family: ui-monospace, Consolas, monospace; font-size: 12px; font-weight: 600; }
.cn { font-size: 11.5px; color: var(--text-2); margin-bottom: 4px; }
.desc { font-size: 11.5px; color: var(--text-3); line-height: 1.45; min-height: 32px; }
</style>
