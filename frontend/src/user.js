// 用户身份（模拟登录）
//
// 真实项目这里应该是登录态 / JWT，本项目没有登录模块，
// 所以首次进站随机发一个 6 位数字存在 localStorage，刷新后还是同一个人。
// 好处：能真正验证出「每人限购一件」和「我的订单」这两个功能。
//
// 抽到这个文件是因为：详情页和订单页都要用它，
// 复制两份的话，以后改身份规则要改两个地方，迟早漏一个。

export function getUserId() {
  let uid = localStorage.getItem('fs_uid')
  if (!uid) {
    uid = String(Math.floor(100000 + Math.random() * 900000))
    localStorage.setItem('fs_uid', uid)
  }
  return Number(uid)
}
