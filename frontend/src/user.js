// 登录凭证（JWT）的存取。
//
// 登录成功后后端返回 JWT，存进 localStorage，刷新后还是同一个人。
// 之后每个请求由 api.js 的请求拦截器自动带上 Authorization 头，
// 前端不再需要（也无法）自己传 userId —— 身份由 token 决定。
//
// 抽到这个文件是因为：详情页、订单页、登录页都要用它，
// 复制多份的话，以后改规则要改多处，迟早漏一个。

const TOKEN_KEY = 'fs_token'

export function getToken() {
  return localStorage.getItem(TOKEN_KEY)
}

export function setToken(token) {
  localStorage.setItem(TOKEN_KEY, token)
}

export function clearToken() {
  localStorage.removeItem(TOKEN_KEY)
}

// 从 JWT 载荷里读出 userId（载荷只是 Base64 编码，前端能解但改不了签名）。
// 仅用于页面展示，任何鉴权判断都由后端做，别信前端这个值。
export function getUserId() {
  const token = getToken()
  if (!token) return null
  try {
    const part = token.split('.')[1].replace(/-/g, '+').replace(/_/g, '/')
    const payload = JSON.parse(atob(part))
    return payload.sub || null
  } catch {
    return null
  }
}