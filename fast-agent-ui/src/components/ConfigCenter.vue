<script setup>
import { ref } from 'vue'
import { ElMessageBox } from 'element-plus'
import ModelTab from './config/ModelTab.vue'
import GeneralTab from './config/GeneralTab.vue'
import ToolTab from './config/ToolTab.vue'

const emit = defineEmits(['close'])

const tabs = [
  { key: 'model', label: '模型配置', comp: ModelTab },
  { key: 'tools', label: '工具', comp: ToolTab },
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
      await ElMessageBox.confirm('有未保存的改动，确定关闭吗？', '关闭配置', {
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
    title="配置"
    width="820px"
    align-center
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
/* 宽度与「高度恒定」在 style.css 的 .config-dialog 里：EP 的 dialog teleport 到 body，
   高度得靠 flex 撑（只给 body 定高时 header/内边距仍会让整框浮动）。这里只管字号。 */
.config-dialog :deep(.el-dialog__body) {
  padding-top: 4px;
  /* 表单、表格、提示统一 14px，不再出现比对话正文小两号的观感 */
  font-size: var(--fs-ui);
}

.config-dialog :deep(.el-tabs__item) {
  font-size: 14.5px;
}

.config-dialog :deep(.el-form-item__label),
.config-dialog :deep(.el-checkbox__label) {
  font-size: var(--fs-ui);
}
</style>
