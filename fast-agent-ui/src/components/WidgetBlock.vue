<script setup>
/** 渲染模型生成的 SVG / HTML 卡片。内容来自 model，已在本机事件流里落盘。 */
import { computed, ref, watch } from 'vue'

const props = defineProps({
  code: { type: String, default: '' },
  title: { type: String, default: '' }
})

const box = ref(null)

// 只接受 SVG / 普通 HTML 片段；剔除 script 与危险属性，避免模型输出直接执行任意 JS
const safe = computed(() => {
  let s = props.code || ''
  s = s.replace(/<!DOCTYPE[^>]*>/gi, '')
  s = s.replace(/<html[\s\S]*?>|<\/html>/gi, '')
  s = s.replace(/<head[\s\S]*?>|<\/head>/gi, '')
  s = s.replace(/<body[\s\S]*?>|<\/body>/gi, '')
  s = s.replace(/<script[\s\S]*?<\/script>/gi, '')
  s = s.replace(/\son\w+\s*=\s*(["']).*?\1/gi, '')
  s = s.replace(/javascript:/gi, '')
  return s.trim()
})

const isSvg = computed(() => /^<svg[\s>]/i.test(safe.value))
</script>

<template>
  <div v-if="safe" class="widget">
    <div v-if="title" class="widget-title">{{ title }}</div>
    <div ref="box" class="widget-body" :class="{ svg: isSvg }" v-html="safe" />
  </div>
</template>

<style scoped>
.widget {
  margin: 8px 0;
  border: 1px solid var(--border, #e5e7eb);
  border-radius: 10px;
  background: var(--bg-card, #fff);
  overflow: hidden;
}

.widget-title {
  padding: 8px 12px;
  font-size: 13px;
  font-weight: 600;
  color: var(--text-2, #374151);
  border-bottom: 1px solid var(--border, #e5e7eb);
}

.widget-body {
  padding: 10px 12px;
  font-size: 14px;
  color: var(--text-1, #111827);
  overflow-x: auto;
}

.widget-body.svg :deep(svg) {
  display: block;
  width: 100%;
  height: auto;
}
</style>
