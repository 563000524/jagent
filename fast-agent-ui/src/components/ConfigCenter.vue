<script setup>
import { ref } from 'vue'
import ModelTab from './config/ModelTab.vue'
import GeneralTab from './config/GeneralTab.vue'
import ToolTab from './config/ToolTab.vue'
import PythonTab from './config/PythonTab.vue'
import SkillTab from './config/SkillTab.vue'

const emit = defineEmits(['dirty-change'])

const tabs = [
  { key: 'tools', label: '工具', comp: ToolTab },
  { key: 'python', label: '环境配置', comp: PythonTab },
  { key: 'skills', label: 'Skill 管理', comp: SkillTab },
  { key: 'general', label: '通用', comp: GeneralTab },
  { key: 'model', label: '模型配置', comp: ModelTab }
]

// 末位是模型配置（用户要求），但默认落在第一个 tab
const active = ref(tabs[0].key)

/** 子面板报告「有未保存改动」，由上层在返回时提醒 */
function markDirty(v) {
  emit('dirty-change', !!v)
}
</script>

<template>
  <div class="config-page">
    <div class="config-body">
      <el-tabs v-model="active" class="config-tabs">
        <el-tab-pane v-for="t in tabs" :key="t.key" :label="t.label" :name="t.key">
          <component :is="t.comp" v-if="active === t.key" @dirty="markDirty" />
        </el-tab-pane>
      </el-tabs>
    </div>
  </div>
</template>

<style scoped>
.config-page {
  flex: 1;
  min-width: 0;
  min-height: 0;
  display: flex;
  flex-direction: column;
  background: var(--panel, #fff);
}
.config-body {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 16px 20px 28px;
  font-size: var(--fs-ui);
}
.config-tabs :deep(.el-tabs__item) { font-size: 14.5px; }
.config-tabs :deep(.el-form-item__label),
.config-tabs :deep(.el-checkbox__label) { font-size: var(--fs-ui); }
</style>
