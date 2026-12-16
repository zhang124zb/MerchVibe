export async function call(path, options = {}) {
  const { method = 'GET', body, headers, signal } = options
  const binary = body instanceof Blob
  const response = await fetch('/api/v1' + path, {
    method,
    credentials: 'same-origin',
    signal,
    headers: {
      Accept: 'application/json',
      ...(body === undefined ? {} : { 'Content-Type': binary ? 'application/octet-stream' : 'application/json' }),
      ...headers,
    },
    body: binary || body === undefined ? body : JSON.stringify(body),
  })
  const result = response.status === 204 ? null : await response.json().catch(() => null)
  if (!response.ok) {
    const error = new Error(result?.message || '请求未成功，请稍后重试。')
    error.status = response.status
    error.code = result?.code
    throw error
  }
  return result
}
