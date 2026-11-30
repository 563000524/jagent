/**
 * 把后端/网络层抛出的错误文本收拾成「一句话」。
 *
 * <p>后端已经在 `ErrorTexts` 里翻译过一次（模型余额不足、Key 失效这类），
 * 这里只是**最后一道闸**：万一后端还没重启、或者某条链路漏了翻译，
 * 界面上也不会出现 `HTTP transport error during streaming: ... 402 | {"error":{...}}`
 * 这种整段英文 JSON —— 那种东西用户既看不懂也做不了任何事。
 *
 * <p>判断规则：命中已知关键字 → 给对应中文建议；含 JSON 花括号 / 过长英文 → 只给通用提示。
 */

const FALLBACK = '调用模型失败，请稍后重试；如果一直失败，请查看日志'

const RULES = [
  {
    test: /insufficient[ _]?balance|insufficient_quota|exceeded your current quota|arrears/i,
    text: '模型账户余额不足，请到模型服务商充值，或在「左下角用户菜单 → 配置 → 模型配置」里换一个可用模型'
  },
  {
    test: /invalid[ _]?api[ _]?key|incorrect api key|unauthor|status 40[13]|authentication/i,
    text: '模型服务拒绝了这次请求：API Key 无效或已失效，请到「左下角用户菜单 → 配置 → 模型配置」检查'
  },
  {
    test: /rate limit|too many requests|status 429/i,
    text: '请求过于频繁，模型服务限流了，请稍后再试'
  },
  {
    test: /model not found|does not exist|no such model|status 404/i,
    text: '模型不存在或接口地址不对，请到「左下角用户菜单 → 配置 → 模型配置」核对模型名与 URL'
  },
  {
    test: /context length|maximum context|too many tokens|status 413/i,
    text: '这一轮的上下文太长了，请精简输入，或新建一个会话再试'
  },
  { test: /timeout|timed out/i, text: '请求模型服务超时了，请稍后重试' },
  {
    test: /unknownhost|connection refused|connection reset|network is unreachable|no route to host/i,
    text: '连不上模型服务，请检查网络与接口地址（本机代理可能没生效）'
  },
  { test: /status 5\d\d/i, text: '模型服务暂时不可用（服务端错误），请稍后重试' }
]

/** 已经像正常人话的中文短句：后端翻译结果、我们自己写的提示，原样保留 */
function looksHuman(s) {
  if (!s) return false
  if (s.length > 60) return false
  // 全是 ASCII 的技术报错（HTTP transport error / Exception …）不算人话
  if (!/[\u4e00-\u9fa5]/.test(s)) return false
  return !/[{}]/.test(s)
}

export function friendlyError(msg) {
  const s = String(msg ?? '').trim()
  if (!s) return FALLBACK
  for (const r of RULES) {
    if (r.test.test(s)) return r.text
  }
  if (looksHuman(s)) return s
  return FALLBACK
}
