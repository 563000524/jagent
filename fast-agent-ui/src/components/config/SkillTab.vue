<script setup>
import { onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { api } from '../../api/bridge'

const skills = ref([])
const loading = ref(true)
const expanded = ref('')

async function load() {
  loading.value = true
  try {
    skills.value = await api.listSkills()
  } catch (e) {
    ElMessage.error('读取 Skill 失败：' + (e?.message || e))
  } finally {
    loading.value = false
  }
}

async function toggle(s) {
  try {
    await api.toggleSkill(s.id, !s.enabled)
    ElMessage.success((s.enabled ? '已禁用 ' : '已启用 ') + s.name)
    await load()
  } catch (e) {
    ElMessage.error('切换失败：' + (e?.message || e))
  }
}

function toggleDetail(s) {
  expanded.value = expanded.value === s.id ? '' : s.id
}

onMounted(load)
</script>

<template>
  <div class="skill-tab" v-loading="loading">
    <div class="tip">
       skill 是给模型看的「说明书」。开关通过目录改名实现，下次新建会话生效。
    </div>

    <div v-if="!skills.length" class="empty">暂无 Skill。初始化内置 Python 后会自动安装文档解析 Skill。</div>

    <div class="cards">
      <template v-for="s in skills" :key="s.id">
        <div class="card" :class="{ off: !s.enabled }">
          <div class="card-top">
            <span class="name">{{ s.name }}</span>
            <el-switch :model-value="s.enabled" size="small" @change="toggle(s)" />
          </div>
          <div class="tags">
            <el-tag size="small" :type="s.source === '全局' ? 'info' : 'warning'" effect="plain">{{ s.source }}</el-tag>
            <el-tag v-if="!s.enabled" size="small" type="danger" effect="plain">已禁用</el-tag>
          </div>
          <div class="desc">{{ s.description || '（无描述）' }}</div>
          <el-button text size="small" class="detail-btn" @click="toggleDetail(s)">
            {{ expanded === s.id ? '收起详情' : '查看详情' }}
          </el-button>
        </div>

        <div v-if="expanded === s.id" class="detail">
          <div class="meta">
            <span>ID：<code>{{ s.id }}</code></span>
            <span>路径：<code>{{ s.path }}</code></span>
          </div>
          <div v-if="s.resources && s.resources.length" class="resources">
            <span>资源：</span>
            <el-tag v-for="r in s.resources" :key="r" size="small" effect="plain">{{ r }}</el-tag>
          </div>
          <pre class="doc">{{ s.documentation || '（SKILL.md 无正文）' }}</pre>
        </div>
      </template>
    </div>
  </div>
</template>

<style scoped>
.skill-tab { padding: 2px 0; }
.tip { font-size: 12.5px; color: var(--text-3, #9ca3af); margin-bottom: 14px; line-height: 1.6; }
.empty { font-size: 13px; color: var(--text-3, #9ca3af); padding: 20px 0; }
.cards { display: grid; grid-template-columns: repeat(auto-fill, minmax(210px, 1fr)); gap: 8px; }
.card {
  border: 1px solid var(--border, #e5e7eb); border-radius: 8px; padding: 9px 11px;
  background: var(--panel, #fff); transition: border-color 0.15s, box-shadow 0.15s;
}
.card:hover { border-color: var(--accent, #409eff); box-shadow: 0 2px 8px rgba(0,0,0,0.05); }
.card.off { opacity: 0.6; }
.card-top { display: flex; align-items: center; justify-content: space-between; gap: 6px; }
.name { font-size: 13px; font-weight: 600; }
.tags { display: flex; gap: 4px; margin-top: 4px; }
.desc { font-size: 11.5px; color: var(--text-2, #6b7280); margin-top: 5px; line-height: 1.45; min-height: 32px; }
.detail-btn { margin-top: 4px; padding: 0; font-size: 12px; }
.detail { grid-column: 1 / -1; margin-top: 2px; padding: 12px 14px; border: 1px solid var(--border, #e5e7eb); border-radius: 10px; background: var(--bg-2, #f9fafb); }
.meta { display: flex; flex-direction: column; gap: 4px; font-size: 12px; color: var(--text-2, #6b7280); }
code { font-family: Consolas, Monaco, monospace; background: var(--bg-2, #f3f4f6); padding: 1px 5px; border-radius: 4px; word-break: break-all; }
.resources { margin-top: 8px; font-size: 12px; display: flex; align-items: center; gap: 5px; flex-wrap: wrap; }
.doc {
  margin: 10px 0 0; max-height: 340px; overflow: auto;
  background: var(--bg-2, #f9fafb); border-radius: 8px; padding: 12px;
  font-size: 12px; line-height: 1.65; white-space: pre-wrap; word-break: break-word;
}
</style>
