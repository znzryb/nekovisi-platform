/**
 * 高校校徽离线解析器（迁移自 RollBoard Studio `public/js/logos.js`）。
 *
 * 优先级：
 *  1. 队伍显式 logo（URL / data URI）
 *  2. 内置 42 所中国高校校徽包（`/rollboard-logos/{FILE}`，完全离线可用）
 *  3. 无匹配或图片加载失败时自动降级为彩色首字圆形徽章
 */

const BUILTIN_FILES: Record<string, string> = {
  bjtu: '/rollboard-logos/BJTU.svg',
  buaa: '/rollboard-logos/BUAA.svg',
  bupt: '/rollboard-logos/BUPT.svg',
  cas: '/rollboard-logos/CAS.svg',
  cuhk: '/rollboard-logos/CUHK.svg',
  dhu: '/rollboard-logos/DHU.png',
  ecnu: '/rollboard-logos/ECNU.svg',
  fdu: '/rollboard-logos/FDU.svg',
  hdu: '/rollboard-logos/HDU.png',
  hit: '/rollboard-logos/HIT.svg',
  hnu: '/rollboard-logos/HNU.svg',
  hust: '/rollboard-logos/HUST.svg',
  nju: '/rollboard-logos/NJU.svg',
  njust: '/rollboard-logos/NJUST.png',
  nuaa: '/rollboard-logos/NUAA.png',
  nwpu: '/rollboard-logos/NWPU.svg',
  pku: '/rollboard-logos/PKU.svg',
  ruc: '/rollboard-logos/RUC.svg',
  scu: '/rollboard-logos/SCU.png',
  scut: '/rollboard-logos/SCUT.png',
  sdu: '/rollboard-logos/SDU.svg',
  seu: '/rollboard-logos/SEU.png',
  shanghaitech: '/rollboard-logos/SHANGHAITECH.svg',
  shu: '/rollboard-logos/SHU.png',
  sjtu: '/rollboard-logos/SJTU.svg',
  su: '/rollboard-logos/SU.svg',
  sufe: '/rollboard-logos/SUFE.svg',
  sustech: '/rollboard-logos/SUSTECH.svg',
  sysu: '/rollboard-logos/SYSU.svg',
  szu: '/rollboard-logos/SZU.svg',
  thu: '/rollboard-logos/THU.svg',
  tongji: '/rollboard-logos/TONGJI.svg',
  uestc: '/rollboard-logos/UESTC.svg',
  usst: '/rollboard-logos/USST.png',
  ustc: '/rollboard-logos/USTC.svg',
  whu: '/rollboard-logos/WHU.svg',
  wu: '/rollboard-logos/WU.svg',
  xdu: '/rollboard-logos/XDU.svg',
  xjtu: '/rollboard-logos/XJTU.svg',
  xmu: '/rollboard-logos/XMU.svg',
  zju: '/rollboard-logos/ZJU.svg',
  zjut: '/rollboard-logos/ZJUT.png',
}

const ALIAS_GROUPS: string[][] = [
  ['THU', '清华大学', '清华', 'Tsinghua University', 'Tsinghua'],
  ['PKU', '北京大学', '北大', 'Peking University', 'Peking'],
  ['SJTU', '上海交通大学', '上海交大', '上交', 'Shanghai Jiao Tong University'],
  ['FDU', '复旦大学', '复旦', 'Fudan University', 'Fudan'],
  ['TONGJI', '同济大学', '同济', 'Tongji University', 'Tongji'],
  ['ECNU', '华东师范大学', '华东师大', '华师大', 'East China Normal University'],
  ['ECUST', '华东理工大学', '华东理工', '华理', 'East China University of Science and Technology'],
  ['SHU', '上海大学', '上大', 'Shanghai University'],
  ['DHU', '东华大学', '东华', 'Donghua University'],
  ['USST', '上海理工大学', '上海理工', '上理', 'University of Shanghai for Science and Technology'],
  ['SUFE', '上海财经大学', '上海财大', '上财', 'Shanghai University of Finance and Economics'],
  ['SHOU', '上海海洋大学', '上海海洋', 'Shanghai Ocean University'],
  ['SMU', '上海海事大学', '上海海事', 'Shanghai Maritime University'],
  ['SUES', '上海工程技术大学', '上海工程大', 'Shanghai University of Engineering Science'],
  ['SHANGHAITECH', '上海科技大学', '上科大', 'ShanghaiTech University', 'ShanghaiTech'],
  ['ZJU', '浙江大学', '浙大', 'Zhejiang University'],
  ['NJU', '南京大学', '南大', 'Nanjing University'],
  ['SEU', '东南大学', '东大', 'Southeast University'],
  ['USTC', '中国科学技术大学', '中科大', 'University of Science and Technology of China'],
  ['HDU', '杭州电子科技大学', '杭电', 'Hangzhou Dianzi University'],
  ['ZJUT', '浙江工业大学', '浙工大', 'Zhejiang University of Technology'],
  ['NJUST', '南京理工大学', '南理工', 'Nanjing University of Science and Technology'],
  ['NUAA', '南京航空航天大学', '南航', 'Nanjing University of Aeronautics and Astronautics'],
  ['SU', '苏州大学', '苏大', 'SUDA', 'Soochow University'],
  ['HUST', '华中科技大学', '华科', '华中科大', 'Huazhong University of Science and Technology'],
  ['WHU', '武汉大学', '武大', 'Wuhan University'],
  ['UESTC', '电子科技大学', '成电', '清水河大学', 'University of Electronic Science and Technology of China'],
  ['SCU', '四川大学', '川大', 'Sichuan University'],
  ['SYSU', '中山大学', '中大', 'Sun Yat-sen University'],
  ['SCUT', '华南理工大学', '华工', '华南理工', 'South China University of Technology'],
  ['XJTU', '西安交通大学', '西交', '西安交大', "Xi'an Jiaotong University"],
  ['NWPU', '西北工业大学', '西工大', 'Northwestern Polytechnical University'],
  ['XDU', '西安电子科技大学', '西电', 'Xidian University'],
  ['HIT', '哈尔滨工业大学', '哈工大', 'Harbin Institute of Technology'],
  ['BUAA', '北京航空航天大学', '北航', 'Beihang University'],
  ['BUPT', '北京邮电大学', '北邮', 'Beijing University of Posts and Telecommunications'],
  ['BJTU', '北京交通大学', '北交', '北京交大', 'Beijing Jiaotong University'],
  ['RUC', '中国人民大学', '人大', 'Renmin University of China'],
  ['XMU', '厦门大学', '厦大', 'Xiamen University'],
  ['SDU', '山东大学', '山大', 'Shandong University'],
  ['HNU', '湖南大学', '湖大', 'Hunan University'],
  ['WU', '西湖大学', '西湖', 'Westlake University'],
  ['SUSTECH', '南方科技大学', '南科大', 'Southern University of Science and Technology', 'SUSTech'],
  ['SZU', '深圳大学', '深大', 'Shenzhen University'],
  ['CAS', '中国科学院', '中国科学院大学', '国科大', 'UCAS', 'Chinese Academy of Sciences'],
  ['CUHK', '香港中文大学（深圳）', '香港中文大学(深圳)', '港中深', 'CUHK(SZ)', 'CUHK (SZ)'],
]

const normKey = (s: unknown) => String(s || '')
  .trim()
  .toLowerCase()
  .replace(/[\s·\-_()（）[\]【】'".,，。]+/g, '')

const aliasToCode = new Map<string, string>()
for (const group of ALIAS_GROUPS) {
  const code = group[0].toLowerCase()
  for (const alias of group) aliasToCode.set(normKey(alias), code)
}

const inlineLogos = new Map<string, string>()
let offlineOnlyBuiltins = false

/**
 * 注册离线单文件 HTML 内联校徽表（key 为 `/rollboard-logos/...` 路径，value 为 `data:` URI）。
 * 正常在线运行时为空，不改变 `resolveTeamLogo` 返回 `/rollboard-logos/...` 的既有契约。
 * 当 `options.offline === true` 时，未成功内联的 `/rollboard-logos/...` 路径直接返回 `null`
 * 以便直接降级首字徽章并跳过开场巡礼图，避免 `file://` 下出现裂图或无效根路径请求。
 */
export function registerInlineLogos(
  map: Record<string, string> | null | undefined,
  options?: { offline?: boolean },
) {
  inlineLogos.clear()
  offlineOnlyBuiltins = Boolean(options?.offline)
  if (!map) return
  for (const [k, v] of Object.entries(map)) {
    if (k && typeof v === 'string' && v) inlineLogos.set(k, v)
  }
}

export function clearInlineLogos() {
  inlineLogos.clear()
  offlineOnlyBuiltins = false
}

export interface LogoTeamLike {
  logo?: string
  org?: string
  orgShort?: string
  name?: string
}

function resolveRawLogoPath(team: LogoTeamLike | null | undefined): string | null {
  if (!team) return null
  if (team.logo && typeof team.logo === 'string') return team.logo
  const org = String(team.org || '').trim()
  const orgShort = String(team.orgShort || '').trim()
  const candidates = [org, orgShort]
  if (org) {
    const base = org.split(/[\s（(—\-/]/)[0]
    if (base && base !== org) candidates.push(base)
  }
  for (const raw of candidates) {
    if (!raw) continue
    const nk = normKey(raw)
    if (nk && BUILTIN_FILES[nk]) return BUILTIN_FILES[nk]
    const code = aliasToCode.get(nk)
    if (code && BUILTIN_FILES[code]) return BUILTIN_FILES[code]
  }
  return null
}

export function resolveTeamLogo(team: LogoTeamLike | null | undefined): string | null {
  const raw = resolveRawLogoPath(team)
  if (!raw) return null
  const inlined = inlineLogos.get(raw)
  if (inlined) return inlined
  if (offlineOnlyBuiltins && raw.startsWith('/rollboard-logos/')) return null
  return raw
}

/** 收集一组队伍实际匹配到的去重内置校徽路径（`/rollboard-logos/...`），用于单文件离线 HTML 按需内联。 */
export function collectBuiltinLogoPaths(teams: ReadonlyArray<LogoTeamLike | null | undefined>): string[] {
  const seen = new Set<string>()
  for (const team of teams) {
    const raw = resolveRawLogoPath(team)
    if (raw && raw.startsWith('/rollboard-logos/')) {
      seen.add(raw)
    }
  }
  return Array.from(seen)
}

/** 渲染徽章 DOM：优先校徽，加载失败或无匹配自动降级为彩色首字圆形徽章 */
export function applyLogoBadge(
  el: HTMLElement | null,
  team: LogoTeamLike | null | undefined,
  fallbackColor: string,
  fallbackText: string,
) {
  if (!el) return
  const url = resolveTeamLogo(team)
  el.style.setProperty('--badge', fallbackColor || '#3b4a63')
  el.textContent = ''
  el.classList.remove('has-logo')
  const fb = document.createElement('span')
  fb.className = 'badge-fallback'
  fb.textContent = fallbackText || '?'
  el.appendChild(fb)
  if (!url) return

  const img = document.createElement('img')
  img.className = 'badge-img'
  img.alt = team?.org ? `${team.org} 校徽` : '校徽'
  img.decoding = 'async'
  img.src = url
  img.onload = () => { el.classList.add('has-logo') }
  img.onerror = () => {
    img.remove()
    el.classList.remove('has-logo')
  }
  el.appendChild(img)
  if (img.complete && img.naturalWidth > 0) el.classList.add('has-logo')
}
