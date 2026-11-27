<script setup>
import { ref, onMounted } from 'vue'
import { ElMessage } from 'element-plus'
import { api, setToken, logFrontend } from '../api/bridge'
import BrandMark from '../components/BrandMark.vue'

const emit = defineEmits(['logged'])

const username = ref('admin')
const password = ref('123456')
const rememberMe = ref(false)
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
    <el-card class="login-card" shadow="always">
      <div class="login-brand">
        <BrandMark :size="30" />
        <span class="login-title">JAgent</span>
      </div>
      <p class="login-sub">本地 AI 工作台 · 登录后开始</p>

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

      <p class="login-tip">开发阶段账号写死在服务端（admin / 123456）</p>
    </el-card>
  </div>
</template>

<style scoped>
.login-wrap {
  height: 100%;
  display: flex;
  align-items: center;
  justify-content: center;
  background: radial-gradient(1200px 600px at 50% -10%, #e8efff 0%, var(--bg) 55%);
}

.login-card {
  width: 372px;
  border-radius: 16px;
  border: 1px solid var(--border);
}

.login-card :deep(.el-card__body) {
  padding: 30px 28px 22px;
}

.login-brand {
  display: flex;
  align-items: center;
  gap: 10px;
}

.login-title {
  font-size: 18px;
  font-weight: 650;
  letter-spacing: 0.3px;
}

.login-sub {
  margin: 6px 0 20px;
  font-size: 12.5px;
  color: var(--text-3);
}

.remember {
  margin-bottom: 14px;
}

.login-btn {
  width: 100%;
  border-radius: 10px;
}

.login-tip {
  margin: 16px 0 0;
  font-size: 11.5px;
  color: var(--text-3);
  text-align: center;
}
</style>
