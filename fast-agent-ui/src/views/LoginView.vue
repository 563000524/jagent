<script setup>
import { ref, onMounted } from 'vue'
import { ElMessage } from 'element-plus'
import { api, setToken, logFrontend } from '../api/bridge'
import BrandMark from '../components/BrandMark.vue'

const emit = defineEmits(['logged'])

const username = ref('admin')
const password = ref('123456')
const rememberMe = ref(true)
const loading = ref(false)

async function submit() {
  const u = username.value.trim()
  if (!u || !password.value) {
    ElMessage.warning('请输入用户名和密码')
    return
  }
  loading.value = true
  try {
    const res = await api.login(u, password.value, rememberMe.value)
    setToken(res.token)
    logFrontend('info', `登录成功: ${res.userId}`)
    emit('logged', res)
  } catch (e) {
    ElMessage.error(String(e?.message || e))
    logFrontend('warn', `登录失败: ${e?.message || e}`)
  } finally {
    loading.value = false
  }
}

onMounted(() => {
  // 本地已有令牌时先探一下是否还有效，有效就直接进主界面
  api
    .me()
    .then((me) => emit('logged', me))
    .catch(() => {
      /* 令牌失效，停留在登录页 */
    })
})
</script>

<template>
  <div class="login-wrap">
    <el-card class="login-card" shadow="never">
      <div class="login-brand">
        <BrandMark :size="30" />
        <span class="login-title">JAgent</span>
      </div>
      <p class="login-sub">本地 AI 工作台</p>

      <el-form label-position="top" @submit.prevent="submit">
        <el-form-item label="用户名">
          <el-input
            v-model="username"
            size="large"
            placeholder="请输入用户名"
            autocomplete="username"
            @keyup.enter="submit"
          />
        </el-form-item>
        <el-form-item label="密码">
          <el-input
            v-model="password"
            type="password"
            size="large"
            show-password
            placeholder="请输入密码"
            autocomplete="current-password"
            @keyup.enter="submit"
          />
        </el-form-item>
        <el-checkbox v-model="rememberMe" class="remember">30 天免登录</el-checkbox>
        <el-button
          type="primary"
          size="large"
          class="login-btn"
          :loading="loading"
          @click="submit"
        >
          登录
        </el-button>
      </el-form>

    </el-card>
  </div>
</template>

<style scoped>
/* 登录页：整块暖色底 + 一张白卡，无渐变无光晕 —— 和主界面同一套「底 + 纸」的关系 */
.login-wrap {
  height: 100%;
  display: flex;
  align-items: center;
  justify-content: center;
  background: var(--bg);
}

.login-card {
  width: 384px;
  border-radius: var(--radius-lg);
  border: 1px solid var(--border);
  background: var(--panel);
}

.login-card :deep(.el-card__body) {
  padding: 34px 32px 26px;
}

.login-brand {
  display: flex;
  align-items: center;
  gap: 10px;
}

.login-title {
  font-size: 18px;
  font-weight: 600;
  letter-spacing: 0.2px;
  color: var(--text);
}

.login-sub {
  margin: 7px 0 26px;
  font-size: 13.5px;
  color: var(--text-3);
}

.login-card :deep(.el-form-item__label) {
  font-size: 14px;
  color: var(--text-2);
  padding-bottom: 6px;
}

.login-card :deep(.el-form-item) {
  margin-bottom: 16px;
}

.login-card :deep(.el-input__inner) {
  font-size: 15px;
}

.remember {
  margin-bottom: 18px;
  height: 20px;
}

.remember :deep(.el-checkbox__label) {
  font-size: 14px;
  color: var(--text-2);
}

.login-btn {
  width: 100%;
  height: 42px;
  border-radius: 9px;
  font-size: 15px;
}

</style>
