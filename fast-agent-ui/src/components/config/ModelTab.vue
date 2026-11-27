<script setup>
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { api } from '../../api/bridge'

const emit = defineEmits(['dirty'])

const models = ref([])
const activeId = ref('')
/**
 * 编辑的是哪一条（本来的 id）。
 * 模型名（id）就是发给模型的模型名，界面上允许改；带上原 id，后端才知道
 * 「这是同一条记录改了名」而不是「新增了一条」。
 */
const originalId = ref('')
const modelsPath = ref('')
const presets = ref({})
const loading = ref(true)
const busy = ref(false)

/** 编辑器：editing=false 时关闭 */
const editing = ref(false)
const isNew = ref(false)
const form = reactive({
  id: '',
  name: '',
  vendor: '',
  url: '',
  apiKey: '',
  supportsToolCall: true,
  supportsImages: false,
  supportsReasoning: true
})

const presetList = computed(() =>
  Object.entries(presets.value || {}).map(([key, v]) => ({ key, ...v }))
)

async function load() {
  loading.value = true
  try {
    const r = await api.listModels()
    models.value = r.models || []
    activeId.value = r.activeId || ''
    modelsPath.value = r.modelsPath || ''
    presets.value = r.presets || {}
  } catch (e) {
    ElMessage.error(String(e?.message || e))
  } finally {
    loading.value = false
  }
}

function openNew() {
  isNew.value = true
  originalId.value = ''
  Object.assign(form, {
    id: '',
    name: '',
    vendor: '',
    url: '',
    apiKey: '',
    supportsToolCall: true,
    supportsImages: false,
    supportsReasoning: true
  })
  editing.value = true
  emit('dirty', true)
}

function openEdit(m) {
  isNew.value = false
  originalId.value = m.id
  Object.assign(form, {
    id: m.id,
    name: m.name || '',
    vendor: m.vendor || '',
    url: m.url || '',
    // 留空：后端会在 key 为空时保留已存的真 Key
    apiKey: '',
    supportsToolCall: !!m.supportsToolCall,
    supportsImages: !!m.supportsImages,
    supportsReasoning: !!m.supportsReasoning
  })
  editing.value = true
  emit('dirty', true)
}

function cancelEdit() {
  editing.value = false
  originalId.value = ''
  emit('dirty', false)
}

function applyPreset(key) {
  const p = presets.value?.[key]
  if (!p) return
  form.vendor = p.vendor
  form.url = p.url
  if (!form.id) form.id = p.model
  if (!form.name) form.name = p.model
}

async function save() {
  if (!form.id || !form.id.trim()) {
    ElMessage.warning('模型名不能为空')
    return
  }
  if (!form.url || !form.url.trim()) {
    ElMessage.warning('接口地址不能为空')
    return
  }
  busy.value = true
  try {
    const wasNew = isNew.value
    const from = originalId.value
    const renamed = !wasNew && from && from !== form.id.trim()
    // 编辑时必须带 originalId：模型名可改，但改完仍是同一条记录
    await api.upsertModel({ ...form }, wasNew ? '' : from)
    editing.value = false
    originalId.value = ''
    emit('dirty', false)
    await load()
    ElMessage.success(wasNew ? '模型已新增' : renamed ? '已保存（模型名已修改）' : '模型已保存')
  } catch (e) {
    ElMessage.error(String(e?.message || e))
  } finally {
    busy.value = false
  }
}

async function activate(id) {
  busy.value = true
  try {
    await api.activateModel(id)
    await load()
    ElMessage.success('已设为默认模型（新会话默认用它）')
  } catch (e) {
    ElMessage.error(String(e?.message || e))
  } finally {
    busy.value = false
  }
}

/** 上移 / 下移：数组顺序即优先级 */
async function move(index, delta) {
  const target = index + delta
  if (target < 0 || target >= models.value.length) return
  const ids = models.value.map((m) => m.id)
  const [moved] = ids.splice(index, 1)
  ids.splice(target, 0, moved)
  busy.value = true
  try {
    const r = await api.reorderModels(ids)
    models.value = r.models || []
    activeId.value = r.activeId || ''
  } catch (e) {
    ElMessage.error(String(e?.message || e))
  } finally {
    busy.value = false
  }
}

async function remove(m) {
  try {
    await ElMessageBox.confirm(`确定删除模型「${m.name || m.id}」吗？`, '删除模型', {
      confirmButtonText: '删除',
      cancelButtonText: '取消',
      type: 'warning'
    })
  } catch {
    return
  }
  busy.value = true
  try {
    const r = await api.deleteModel(m.id)
    models.value = r.models || []
    activeId.value = r.activeId || ''
    ElMessage.success('已删除')
  } catch (e) {
    ElMessage.error(String(e?.message || e))
  } finally {
    busy.value = false
  }
}

async function openDir() {
  try {
    await api.openDir('models')
  } catch (e) {
    ElMessage.error(String(e?.message || e))
  }
}

onMounted(load)
</script>

<template>
  <div class="wrap">
    <div class="bar">
      <div class="path">
        配置文件：<code>{{ modelsPath }}</code>
        <el-button text size="small" @click="openDir">打开目录</el-button>
      </div>
      <el-button type="primary" :disabled="busy || editing" @click="openNew">新增模型</el-button>
    </div>

    <el-alert v-if="!loading && models.length" type="info" :closable="false" class="tip">
      <template #title>
        标 <b>●</b> 的是<b>默认模型</b>（新会话默认用它），被删或没配 Key 时按顺序取下一个可用的。
        <b>预设</b>来自 <code>application.yml</code>，随应用发布、界面只读；<b>自定义</b>写在
        <code>models.json</code>，可增删改，顺序即优先级。
      </template>
    </el-alert>

    <el-empty v-if="!loading && !models.length" description="还没有可用模型，点「新增模型」添加一条" />

    <el-table
      v-else
      v-loading="loading"
      :data="models"
      size="small"
      :row-class-name="({ row }) => (row.active ? 'row-on' : '')"
    >
      <el-table-column label="默认" width="62" align="center">
        <template #default="{ row }">
          <el-button v-if="!row.active" text size="small" :disabled="busy" @click="activate(row.id)">
            ○
          </el-button>
          <span v-else class="dot" title="默认模型：新会话用它">●</span>
        </template>
      </el-table-column>

      <el-table-column label="优先级" width="86" align="center">
        <template #default="{ row, $index }">
          <template v-if="!row.preset">
            <el-button
              text
              size="small"
              :disabled="busy || $index === 0"
              title="上移"
              @click="move($index, -1)"
            >
              ↑
            </el-button>
            <el-button
              text
              size="small"
              :disabled="busy || $index === models.length - 1"
              title="下移"
              @click="move($index, 1)"
            >
              ↓
            </el-button>
          </template>
          <span v-else class="dim" title="预设的顺序由配置文件决定">—</span>
        </template>
      </el-table-column>

      <el-table-column label="名称" min-width="200">
        <template #default="{ row }">
          <div class="nm">
            {{ row.name || row.id }}
            <el-tag v-if="row.preset" size="small" class="tag">预设</el-tag>
          </div>
          <div class="url">{{ row.url }}</div>
        </template>
      </el-table-column>

      <el-table-column prop="id" label="模型名" min-width="170">
        <template #default="{ row }"><span class="mono">{{ row.id }}</span></template>
      </el-table-column>

      <el-table-column prop="vendor" label="厂商" width="120" />

      <el-table-column label="Key" width="86" align="center">
        <template #default="{ row }">
          <el-tag :type="row.hasApiKey ? 'success' : 'danger'" size="small">
            {{ row.hasApiKey ? '已配置' : '未配置' }}
          </el-tag>
        </template>
      </el-table-column>

      <el-table-column label="" width="120" align="right">
        <template #default="{ row }">
          <template v-if="!row.preset">
            <el-button text size="small" :disabled="busy || editing" @click="openEdit(row)">编辑</el-button>
            <el-button text size="small" type="danger" :disabled="busy" @click="remove(row)">删除</el-button>
          </template>
          <span v-else class="dim" title="预设写在 application.yml 里，界面只读">配置文件</span>
        </template>
      </el-table-column>
    </el-table>

    <!-- 编辑器 -->
    <el-dialog
      v-model="editing"
      :title="isNew ? '新增模型' : '编辑模型'"
      width="560px"
      append-to-body
      @closed="emit('dirty', false)"
    >
      <el-form label-position="top">
        <el-form-item label="供应商预设">
          <el-select :model-value="''" placeholder="选择后自动填入地址与模型名" @change="applyPreset">
            <el-option
              v-for="p in presetList"
              :key="p.key"
              :label="`${p.vendor} — ${p.model}`"
              :value="p.key"
            />
          </el-select>
        </el-form-item>

        <el-row :gutter="12">
          <el-col :span="12">
            <el-form-item label="模型名（同时作为 model 参数）">
              <el-input v-model="form.id" placeholder="deepseek-ai/DeepSeek-V4-Flash" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="显示名称">
              <el-input v-model="form.name" placeholder="留空则用模型名" />
            </el-form-item>
          </el-col>
        </el-row>

        <el-form-item label="接口地址（完整路径）">
          <el-input v-model="form.url" placeholder="https://api.siliconflow.cn/v1/chat/completions" />
          <div class="tip">填到 /chat/completions；只填到 /v1 也可以，程序会补全默认路径</div>
        </el-form-item>

        <el-row :gutter="12">
          <el-col :span="12">
            <el-form-item label="厂商">
              <el-input v-model="form.vendor" placeholder="Custom" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="API Key">
              <el-input
                v-model="form.apiKey"
                type="password"
                show-password
                :placeholder="isNew ? 'sk-...' : '留空则不修改已保存的 Key'"
              />
            </el-form-item>
          </el-col>
        </el-row>

        <el-form-item label="能力">
          <el-checkbox v-model="form.supportsToolCall">支持工具调用</el-checkbox>
          <el-checkbox v-model="form.supportsImages">支持图片输入</el-checkbox>
          <el-checkbox v-model="form.supportsReasoning">支持推理过程</el-checkbox>
        </el-form-item>
      </el-form>

      <template #footer>
        <el-button @click="cancelEdit">取消</el-button>
        <el-button type="primary" :loading="busy" @click="save">保存</el-button>
      </template>
    </el-dialog>

    <p class="foot-tip">
      一条记录 = 一个可用模型，保存后写入 <code>models.json</code>（与 WorkBuddy 同结构，可互换）。
      列表顺序即优先级。
    </p>
  </div>
</template>

<style scoped>
.wrap {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}

.path {
  font-size: 11.5px;
  color: var(--text-3);
  word-break: break-all;
}

.path code,
.tip code,
.foot-tip code {
  background: var(--panel-2);
  padding: 1px 4px;
  border-radius: 3px;
}

.tip {
  font-size: 11.5px;
  line-height: 1.7;
}

.tip :deep(.el-alert__title) {
  font-size: 11.5px;
  line-height: 1.7;
  color: var(--text-2);
}

.tag {
  margin-left: 6px;
}

.dim {
  color: var(--text-3);
  font-size: 11.5px;
}

.nm {
  font-weight: 600;
}

.url {
  font-size: 11px;
  color: var(--text-3);
  word-break: break-all;
}

.mono {
  font-family: ui-monospace, Consolas, monospace;
  font-size: 11.5px;
}

.dot {
  color: var(--el-color-primary);
}

.wrap :deep(.row-on) {
  background: rgba(47, 107, 255, 0.06);
}

.foot-tip {
  font-size: 11.5px;
  color: var(--text-3);
  line-height: 1.6;
  margin: 0;
}
</style>
