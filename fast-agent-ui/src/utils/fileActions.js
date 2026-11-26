import { ref } from 'vue'
import { api } from '../api/bridge'

/**
 * 文件卡片上的三个动作，卡片本体与右侧预览抽屉共用一份。
 *
 * 抽出来是因为两处都要「另存为 / 打开 / 打开所在文件夹」，而复制一遍就会有两个
 * busy 状态 —— 迟早改漏一处。
 *
 * <p>动作只传路径：文件就是磁盘上那个文件，没有 id。
 *
 * @param {() => object} getFile 取当前文件（用函数而不是对象：调用方换文件时不必重建）
 * @param {(msg: string) => void} notify 结果提示
 */
export function useFileActions(getFile, notify) {
  /** 正在执行的动作，避免连点弹两个对话框 */
  const busy = ref('')

  async function act(kind) {
    const file = getFile()
    if (!file || !file.path || busy.value) return
    busy.value = kind
    try {
      if (kind === 'save') {
        const r = await api.saveFileAs(file.path)
        if (r && r.cancelled) return
        notify(`已保存到 ${r.path}`)
      } else if (kind === 'open') {
        await api.openFile(file.path)
      } else {
        await api.revealFile(file.path)
      }
    } catch (e) {
      notify(String(e?.message || e))
    } finally {
      busy.value = ''
    }
  }

  return { busy, act }
}
