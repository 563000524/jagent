<script setup>
import { onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { api } from '../../api/bridge'

const emit = defineEmits(['dirty'])

const loading = ref(true)
const busy = ref(false)
const dataDir = ref('')

const form = reactive({
  systemPrompt: '',
  temperature: 0.7,
  enableThinking: true,
  maxHistory: 20
})

async function load() {
  loading.value = true
  try {
    const c = await api.getConfig()
    form.systemPrompt = c.systemPrompt || ''
    form.temperature = c.temperature ?? 0.7
    form.enableThinking = !!c.enableThinking
    form.maxHistory = c.maxHistory ?? 20
    dataDir.value = c.agentDir || ''
  } catch (e) {
    ElMessage.error(String(e?.message || e))
  } finally {
    loading.value = false
  }
}

async function save() {
  busy.value = true
  try {
    await api.saveConfig({ ...form })
    emit('dirty', false)
    ElMessage.success('已保存')
  } catch (e) {
    ElMessage.error(String(e?.message || e))
  } finally {
    busy.value = false
  }
}

async function openDir(name) {
  try {
    await api.openDir(name)
  } catch (e) {
    ElMessage.error(String(e?.message || e))
  }
}

onMounted(load)
</script>

<template>
  <div v-loading="loading" class="wrap">
    <template v-if="!loading">
      <el-form label-position="top">
        <el-form-item label="系统提示词">
          <el-input
            v-model="form.systemPrompt"
            type="textarea"
            :rows="6"
            resize="vertical"
            placeholder="决定 agent 的人格与工作方式"
            @input="emit('dirty', true)"
          />
        </el-form-item>

        <el-row :gutter="16">
          <el-col :span="14">
            <el-form-item :label="`温度 ${form.temperature}`">
              <el-slider
                v-model="form.temperature"
                :min="0"
                :max="1.5"
                :step="0.1"
                show-input
                :show-input-controls="false"
                size="small"
                @input="emit('dirty', true)"
              />
            </el-form-item>
          </el-col>
          <el-col :span="10">
            <el-form-item label="上下文条数上限（N 轮）">
              <el-input-number
                v-model="form.maxHistory"
                :min="1"
                :max="100"
                size="small"
                controls-position="right"
                @change="emit('dirty', true)"
              />
            </el-form-item>
          </el-col>
        </el-row>

        <el-form-item label="推理">
          <el-switch
            v-model="form.enableThinking"
            active-text="启用深度思考（enable_thinking，部分模型支持）"
            @change="emit('dirty', true)"
          />
        </el-form-item>
      </el-form>

      <div class="foot">
        <el-button type="primary" :loading="busy" @click="save">保存</el-button>
      </div>

      <el-divider content-position="left">数据位置</el-divider>
      <div class="path-row">
        <span class="path-label">数据根目录</span>
        <code>{{ dataDir }}</code>
        <el-button text size="small" @click="openDir('agent')">打开</el-button>
      </div>
    </template>
  </div>
</template>

<style scoped>
.wrap {
  display: flex;
  flex-direction: column;
  gap: 8px;
  min-height: 120px;
}

.foot {
  display: flex;
  justify-content: flex-end;
}

.path-row {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 11.5px;
  color: var(--text-3);
}

.path-label {
  width: 92px;
  flex: none;
  color: var(--text-2);
}

.path-row code {
  flex: 1;
  word-break: break-all;
}
</style>
