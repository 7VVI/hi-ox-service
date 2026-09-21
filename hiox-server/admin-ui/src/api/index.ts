/** 会话失效统一踢回登录页（sa-token 401；location 跳转后后续代码不再执行）。 */
function redirectToLogin(): void {
  location.href = '/admin/login'
}

/** Result 信封解包的 fetch 客户端：失败抛用户可读错误。 */
export async function api(path: string, opts?: RequestInit): Promise<any> {
  // cache:'no-store'：控制台数据接口禁用浏览器缓存——否则新建/删除后重新拉取
  // 会命中 GET 缓存，出现“操作成功但列表不变”的假象
  // credentials:'include'：前后端分离跨域部署时也携带 sa-token 会话 cookie
  const res = await fetch(path, { cache: 'no-store', credentials: 'include', ...opts })
  if (res.status === 401) {
    redirectToLogin()
    throw new Error('登录已过期，正在跳转登录页…')
  }
  const data = await res.json().catch(() => ({}))
  // 统一 Result 信封 { code, msg, data }（code=200 成功）；失败抛 msg（面向用户）
  if (!res.ok || (typeof data.code === 'number' && data.code !== 200)) {
    throw new Error(data.msg || data.error || `HTTP ${res.status}`)
  }
  return data.data !== undefined ? data.data : data
}

/** XHR 上传（fetch 拿不到上传进度）。 */
export function uploadXhr(url: string, fd: FormData, onProgress?: (pct: number) => void): Promise<any> {
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest()
    xhr.open('POST', url)
    // 跨域部署时携带 sa-token 会话 cookie
    xhr.withCredentials = true
    xhr.upload.onprogress = e => {
      if (e.lengthComputable && onProgress) onProgress((e.loaded / e.total) * 100)
    }
    xhr.onload = () => {
      let data: any = {}
      try {
        data = JSON.parse(xhr.responseText)
      } catch {
        /* 空响应体 */
      }
      if (xhr.status === 401) {
        redirectToLogin()
        reject(new Error('登录已过期，正在跳转登录页…'))
        return
      }
      if (xhr.status >= 200 && xhr.status < 300) resolve(data)
      else reject(new Error(data.error || data.message || `HTTP ${xhr.status}`))
    }
    xhr.onerror = () => reject(new Error('网络错误'))
    xhr.send(fd)
  })
}
