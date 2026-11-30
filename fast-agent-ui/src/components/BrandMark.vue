<script setup>
/**
 * 品牌图标（JAgent）：圆角渐变（陶土色）小方块 + 白色 J。
 *
 * 用内联 SVG 而不是位图：任意尺寸都清晰，也不用往 `public/` 里塞多份不同分辨率的图。
 * 渐变 id 必须每个实例唯一 —— 同一页面出现两个同名 `<defs>` 时，浏览器只认第一个。
 */
defineProps({
  /** 边长（px） */
  size: { type: [Number, String], default: 26 }
})

let seq = 0
const gid = `jagent-mark-${++seq}`
</script>

<template>
  <svg
    class="brand-mark"
    :width="size"
    :height="size"
    viewBox="0 0 32 32"
    role="img"
    aria-label="JAgent"
  >
    <defs>
      <linearGradient :id="gid" x1="0" y1="0" x2="32" y2="32" gradientUnits="userSpaceOnUse">
        <stop offset="0" stop-color="#c06a3f" />
        <stop offset="1" stop-color="#8f3d1c" />
      </linearGradient>
    </defs>
    <rect x="0" y="0" width="32" height="32" rx="9.5" :fill="`url(#${gid})`" />
    <path
      d="M9.6 15.8C9.6 20.7 12.2 23.5 15.6 23.5C18.9 23.5 21.2 21.1 21.2 17L21.2 8.5"
      fill="none"
      stroke="#fff"
      stroke-width="3.2"
      stroke-linecap="round"
      stroke-linejoin="round"
    />
  </svg>
</template>

<style scoped>
.brand-mark {
  flex: none;
  display: block;
}
</style>
