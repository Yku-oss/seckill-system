// 商品图片：静态映射
//
// 为什么不用数据库字段：
//   现在只有 3 个固定商品，加一列 image_url 要改 DDL + 实体 + Mapper + 预热逻辑，
//   收益和成本不成比例。等真做「商品可增删」的后台时，必须迁到数据库。
//
// 图片在 frontend/public/images/ 下，构建后由 nginx 直接当静态资源发出去，
// 路径以 / 开头就是从站点根目录找，和后端接口无关。

const MAP = {
  1: '/images/goods-1.jpg', // 限量黑金礼盒
  2: '/images/goods-2.jpg', // 桂电限定文创徽章套装
  3: '/images/goods-3.jpg', // 机械键盘 87 键 静音红轴
  4: '/images/goods-4.jpg', // 限定帆布托特包
  5: '/images/goods-5.jpg', // 手工皮革钱包
  6: '/images/goods-6.jpg'  // 联名机械鼠标
}

// 没有配图的商品返回 null，模板里用 v-if 判断，别让 <img> 去请求一个 404
export function goodsImage(id) {
  return MAP[id] || null
}
