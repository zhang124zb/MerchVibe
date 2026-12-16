import { gallery } from './content'
import serum from './landing-assets/case-01.jpg'
import earbuds from './landing-assets/case-04.jpg'
import lipstick from './landing-assets/case-05.jpg'
import presenter from './landing-assets/case-06.jpg'
import tea from './landing-assets/case-07.jpg'
import jewelry from './landing-assets/case-08.jpg'

export const caseCategories = ['电商', '口播', '商品图', 'TVC', '漫剧', '仿真人剧']

const originals = gallery.map((work, index) => ({
  ...work,
  src: work.image,
  section: ['商品图', 'TVC', '电商', '商品图'][index],
  dimensions: [380, 252],
  ratio: '3:2',
}))

export const cases = [
  ...originals,
  {
    title: '翡翠精华', section: '电商', src: serum, kind: 'image', dimensions: [1152, 2047], ratio: '9:16',
    note: '护肤商品 · 瓶身细节',
    prompt: '为一款精华制作电商商品广告图。保留产品包装和已有文字，以深绿背景衬托玻璃瓶身，使用柔光呈现液体质感，为产品卖点留白。',
  },
  {
    title: '无线耳机产品视觉', section: '电商', src: earbuds, kind: 'image', dimensions: [1330, 1773], ratio: '3:4',
    note: '消费电子 · 科技视觉',
    prompt: '以无线耳机和充电盒为画面主体，使用深色背景和冷色侧光突出外壳材质，准确保留产品形状与细节，不添加未经确认的功能或参数。',
  },
  {
    title: '暗红唇膏', section: '电商', src: lipstick, kind: 'image', dimensions: [1152, 2047], ratio: '9:16',
    note: '美妆商品 · 色彩和结构',
    prompt: '为一款唇膏设计竖版商品主视觉。以暖调侧光突出膏体质感和外壳结构，颜色参考实物，背景简洁，为色号与卖点预留空间。',
  },
  {
    title: '通勤口播布景', section: '口播', src: presenter, kind: 'image', dimensions: [1920, 1081], ratio: '16:9',
    note: '口播画面参考 · 横版',
    prompt: '设计一张通勤品类口播用背景画面，主体面向镜头，商品位于取景范围内，使用自然柔光，给字幕留出干净的下方区域。',
  },
  {
    title: '琥珀茶饮', section: '商品图', src: tea, kind: 'image', dimensions: [1330, 1773], ratio: '3:4',
    note: '食品饮料 · 通透质感',
    prompt: '为茶饮制作电商主图。用暖色自然光凸显茶汤通透感和杯壁细节，采用低干扰的中性色背景，避免添加包装未注明的成分和功效。',
  },
  {
    title: '平安扣品牌视觉', section: 'TVC', src: jewelry, kind: 'image', dimensions: [1152, 2047], ratio: '9:16',
    note: '品牌广告画面参考 · 珠宝',
    prompt: '为一款平安扣饰品设计广告视觉。使用侧逆光呈现玉石边缘通透感和纹理，重点突出产品轮廓，勿改变款式或添加认证与价格。',
  },
]

export const caseGroups = caseCategories.map(title => ({ title, entries: cases.filter(work => work.section === title) }))
