<script setup>
import { onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { api } from '../../api/bridge'

const emit = defineEmits(['dirty'])

const loading = ref(true)
const busy = ref(false)
const groups = ref([])
/** 默认展开的分组 */
const openGroups = ref(['file', 'exec', 'task', 'deliver'])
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

async function save() {
  busy.value = true
  try {
    const enabled = []
    for (const g of groups.value) {
      for (const t of g.tools) {
        if (t.implemented && on[t.name]) enabled.push(t.name)
      }
    }
    await api.saveTools(enabled)
    emit('dirty', false)
    ElMessage.success('已保存，新会话生效')
  } catch (e) {
    ElMessage.error(String(e?.message || e))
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

      <el-collapse v-model="openGroups">
        <el-collapse-item v-for="g in groups" :key="g.key" :name="g.key">
          <template #title>
            <span class="group-title">{{ g.label }}</span>
            <span class="group-count">
              {{ g.tools.filter((t) => t.implemented && on[t.name]).length }} /
              {{ g.tools.filter((t) => t.implemented).length }}
            </span>
          </template>

          <div class="rows">
            <div v-for="t in g.tools" :key="t.name" class="row" :class="{ off: !t.implemented }">
              <el-switch
                v-model="on[t.name]"
                :disabled="!t.implemented"
                size="small"
                @change="emit('dirty', true)"
              />
              <div class="meta">
                <div class="line1">
                  <span class="wb">{{ t.wbName }}</span>
                  <span class="cn">{{ t.label }}</span>
                  <code class="tool-name">{{ t.name }}</code>
                  <el-tag v-if="!t.implemented" size="small" type="info">未实现</el-tag>
                </div>
                <div class="desc">{{ t.desc }}</div>
              </div>
            </div>
          </div>
        </el-collapse-item>
      </el-collapse>

      <div class="foot">
        <el-button type="primary" :loading="busy" @click="save">保存</el-button>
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

.group-title {
  font-weight: 600;
}

.group-count {
  margin-left: 8px;
  font-size: 12px;
  color: var(--text-3);
}

.rows {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.row {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  padding: 7px 4px;
  border-radius: 6px;
}

.row:hover {
  background: var(--bg-2, rgba(0, 0, 0, 0.03));
}

.row.off {
  opacity: 0.55;
}

.meta {
  flex: 1;
  min-width: 0;
}

.line1 {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.wb {
  font-family: ui-monospace, Consolas, monospace;
  font-size: 13px;
  font-weight: 600;
}

.cn {
  font-size: 12.5px;
  color: var(--text-2);
}

.tool-name {
  font-size: 11.5px;
  color: var(--text-3);
  background: var(--bg-2, rgba(0, 0, 0, 0.04));
  padding: 1px 5px;
  border-radius: 4px;
}

.desc {
  font-size: 12px;
  color: var(--text-3);
  margin-top: 2px;
}

.foot {
  display: flex;
  justify-content: flex-end;
}
</style>
