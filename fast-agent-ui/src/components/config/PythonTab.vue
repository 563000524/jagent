<script setup>
import { onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { api } from '../../api/bridge'

const status = ref({ installed: false, enabled: false, version: '', pythonPath: '', progress: '', libraries: [] })
const busy = ref(false)

async function load() {
  try {
    status.value = await api.pythonStatus()
  } catch (e) {
    ElMessage.error('读取状态失败：' + (e?.message || e))
  }
}

async function toggle(v) {
  busy.value = true
  try {
    if (v && !status.value.installed) {
      await api.pythonInit()
    }
    await api.pythonEnable(v)
    await load()
  } catch (e) {
    ElMessage.error('设置失败：' + (e?.message || e))
    await load()
  } finally {
    busy.value = false
  }
}

onMounted(load)
</script>

<template>
  <div class="python-tab" v-loading="busy">
    <div class="row">
      <span>Python 环境</span>
      <el-switch :model-value="status.enabled" :loading="busy" @change="toggle" />
    </div>
  </div>
</template>

<style scoped>
.python-tab { padding: 8px 0; }
.row { display: flex; align-items: center; justify-content: space-between; max-width: 420px; }
</style>
