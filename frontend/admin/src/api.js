export class ApiError extends Error {
  constructor(status, message, code) {
    super(message)
    this.status = status
    this.code = code
  }
}

export async function api(path, options = {}) {
  const response = await fetch('/api/admin/v1' + path, {
    credentials: 'same-origin',
    ...options,
    headers: { Accept: 'application/json', ...options.headers },
  })
  const contentType = response.headers.get('content-type') || ''
  const data = contentType.includes('application/json') ? await response.json() : null
  if (!response.ok) {
    const fallback = response.status === 401 ? '请先登录管理端' : '服务暂不可用，请稍后重试'
    throw new ApiError(response.status, data?.message || fallback, data?.code)
  }
  return data
}

export function post(path, payload, headers) {
  return api(path, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', ...headers },
    body: payload === undefined ? undefined : JSON.stringify(payload),
  })
}
