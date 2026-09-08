import { reactive } from 'vue'

export interface UploadCardItem {
  id: number
  name: string
  progress: number
  status: string
  done: boolean
  failed: boolean
}

interface UploadState {
  cards: UploadCardItem[]
}

const state: UploadState = reactive({ cards: [] })
let seq = 0

export function useUploadCards(): UploadState {
  return state
}

export interface UploadCardHandle {
  progress(pct: number): void
  parsing(): void
  done(chunks: number, label?: string): void
  fail(msg: string): void
}

/** 上传进度卡（右下角，网盘式体验）：返回进度更新句柄。 */
export function addUploadCard(file: File): UploadCardHandle {
  const id = ++seq
  state.cards.push({ id, name: file.name, progress: 0, status: '上传中 0%', done: false, failed: false })
  const find = () => state.cards.find(c => c.id === id)
  const finish = (text: string, failed: boolean) => {
    const c = find()
    if (!c) return
    c.progress = 100
    c.status = text
    c.done = !failed
    c.failed = failed
    setTimeout(() => {
      const i = state.cards.findIndex(x => x.id === id)
      if (i >= 0) state.cards.splice(i, 1)
    }, failed ? 6000 : 4000)
  }
  return {
    progress(pct) {
      const c = find()
      if (c) {
        c.progress = Math.min(100, pct)
        c.status = '上传中 ' + Math.floor(pct) + '%'
      }
    },
    parsing() {
      const c = find()
      if (c) c.status = '解析入库中…'
    },
    done(chunks, label) {
      finish(label || (chunks > 0 ? `已入库 · ${chunks} 个分块` : '已上传 · 后台处理中'), false)
    },
    fail(msg) {
      finish('失败：' + msg, true)
    },
  }
}
