<script setup>
import { ref } from 'vue'
import { ElMessageBox } from 'element-plus'
import ModelTab from './config/ModelTab.vue'
import GeneralTab from './config/GeneralTab.vue'

const emit = defineEmits(['close'])

const tabs = [
  { key: 'model', label: '模型配置', comp: ModelTab },
  { key: 'general', label: '通用', comp: GeneralTab }
]

const active = ref('model')
const dirty = ref(false)

/** 子面板报告「有未保存改动」，关窗前提醒一下 */
function markDirty(v) {
  dirty.value = !!v
}

async function tryClose() {
  if (dirty.value) {
    try {
      await ElMessageBox.confirm('有未保存的改动，确定关闭吗？', '关闭配置中心', {
        confirmButtonText: '放弃改动',
        cancelButtonText: '继续编辑',
        type: 'warning'
      })
    } catch {
      return
    }
  }
  emit('close')
}
</script>

<template>
  <el-dialog
    :model-value="true"
    title="配置中心"
    width="760px"
    top="6vh"
    :close-on-click-modal="false"
    class="config-dialog"
    @update:model-value="(v) => !v && tryClose()"
    @close="tryClose"
  >
    <el-tabs v-model="active">
      <el-tab-pane v-for="t in tabs" :key="t.key" :label="t.label" :name="t.key">
        <component :is="t.comp" v-if="active === t.key" @dirty="markDirty" />
      </el-tab-pane>
    </el-tabs>
  </el-dialog>
</template>

<style scoped>
.config-dialog :deep(.el-dialog__body) {
  height: 68vh;
  overflow-y: auto;
  padding-top: 4px;
}
</style>
