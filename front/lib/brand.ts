/**
 * 择栖 (ZeQi) 全站品牌元信息与结构化版本迭代日志。
 *
 * 约定：
 * - 版本号与 build.gradle.kts / front/package.json / front/server.config.js 保持同步。
 * - 每次发布新版本时，在 CHANGELOG 数组顶部追加一条记录即可自动激活侧边栏红点提示与更新日志弹窗。
 */

export const BRAND = {
  name: process.env.APP_NAME || '择栖',
  englishName: process.env.APP_ENGLISH_NAME || 'ZeQi',
  slogan: process.env.APP_SLOGAN || '良禽择善木而栖',
  subtitle: 'AI 求职决策工作台',
  version: process.env.APP_VERSION || '1.1.8',
  author: 'banbanzhige',
  contactEmail: 'banbanzhige@gmail.com',
  repoUrl: 'https://github.com/banbanzhige/zeqi',
  bilibiliVideoUrl: 'https://www.bilibili.com/video/BV1L3CVzsEFK/',
  licenseName: 'PolyForm Noncommercial 1.0.0',
} as const

export const SEEN_CHANGELOG_VERSION_KEY = 'zeqi_seen_changelog_version_v1'

export type ChangelogCategory = 'feat' | 'improve' | 'ui' | 'fix'

export interface ChangelogItem {
  category: ChangelogCategory
  text: string
}

export interface ChangelogRelease {
  version: string
  date: string
  title: string
  summary: string
  highlight?: boolean
  items: ChangelogItem[]
}

export const CHANGELOG_CATEGORY_META: Record<
  ChangelogCategory,
  { label: string; className: string }
> = {
  feat: {
    label: '新功能',
    className:
      'bg-emerald-500/12 text-emerald-700 dark:bg-emerald-500/18 dark:text-emerald-300 border-emerald-500/20',
  },
  improve: {
    label: '优化',
    className:
      'bg-blue-500/12 text-blue-700 dark:bg-blue-500/18 dark:text-blue-300 border-blue-500/20',
  },
  ui: {
    label: '体验',
    className:
      'bg-violet-500/12 text-violet-700 dark:bg-violet-500/18 dark:text-violet-300 border-violet-500/20',
  },
  fix: {
    label: '修复',
    className:
      'bg-amber-500/14 text-amber-800 dark:bg-amber-500/18 dark:text-amber-300 border-amber-500/25',
  },
}

export const CHANGELOG: ChangelogRelease[] = [
  {
    version: '1.1.8',
    date: '2026-12-11',
    title: '浏览器内核兜底切换与一键脱敏体检、五平台按距离排序、AI 并发可调与登录会话加固',
    summary:
      '新增采集浏览器内核兜底切换（内置开源 Chromium 优先，支持切换本机 Chrome / Edge 与自定义路径，按内核隔离数据目录）、直连/系统代理策略、5 项一键环境体检与强脱敏诊断包导出；国内 5 平台全面支持统一常驻出发点与按距离排序，开放 AI 研判并发提速与限额自定义解锁，并系统性加固全平台登录会话持久化与智联投递回执识别。',
    highlight: true,
    items: [
      {
        category: 'feat',
        text: '新增采集浏览器内核兜底切换与代理策略：默认优先使用内置开源 Chromium，遇特定站点风控或登录不稳时可在「设置 → 外观与隐私」切换本机 Chrome / Edge 或自定义 Chromium 内核，各内核独立隔离数据目录并保留登录态；同步支持「直连 / 跟随系统代理」与采集/扫码零中断的安全空闲重启',
      },
      {
        category: 'feat',
        text: '上线「一键环境与风控体检」及强脱敏诊断包：在「设置 → 关于与更新」提供 5 项本地自检（浏览器可用性、伪装指纹、网络连通、凭证状态与近期异常），异常时支持一键切换浏览器内核快速恢复，并支持先预览确认再导出白名单强脱敏 .zip 诊断包',
      },
      {
        category: 'feat',
        text: '国内五平台（Boss 直聘、智联招聘、猎聘、51job、央国企招聘）统一常驻出发点与「按距离排序」：在「求职偏好」「岗位列表」或「市场行情地图」任一处设置常驻点自动三端同步，无需地图 Key 即可四级降级测距，并按城市独立保存保护跨城隐私',
      },
      {
        category: 'feat',
        text: '放开 AI 研判限额与并发上限：AI 每日深度研判上限支持自定义或 0 不限，新增 1–32 并发可调与同公司跨平台背调去重；放开推送频控、岗位池水位闸与多 Offer 对比上限，外站采集/投递限额默认开启风控保护、经二次风险确认可按需解锁',
      },
      {
        category: 'improve',
        text: '跨行业内置技能词库扩充至 217 条：重点补齐制造/供应链/工程、外贸/物流/零售服务与财务/金融/法务词条，将内置英文别名覆盖率提升至 95% 并收窄偏泛缩写防误标（感谢 @Acfufu 贡献 PR #15）',
      },
      {
        category: 'fix',
        text: '系统性加固全 5 平台登录会话持久化与掉线判定：禁止陈旧备份凭证覆盖较新的浏览器登录态、及时回写轮换后的新凭证、明确区分「登录失效」与「需要安全验证」、超时安全探测防误判掉线，并完善退出登录与跨内核切换时的凭证清理',
      },
      {
        category: 'fix',
        text: '修复智联招聘投递返回「已向对方发送简历和打招呼语」时回执漏判导致批量投递队列暂停的问题，并自动跳过已投递岗位防止重复跟进',
      },
    ],
  },
  {
    version: '1.1.7',
    date: '2026-12-09',
    title: '外聘网出海全闭环、5 平台受控批量投递、沟通参谋与行情平滑动效',
    summary:
      '新增第 6 招聘平台「外聘网」（含大洲-子区-国家三级地区筛选、登录采集、简历/期望同步与站内投递）、5 平台受控「批量确认打招呼/投递」、投后沟通回复参谋/拒岗洞察/跟进简报、岗位池防积压水位闸，并升级市场行情双平台复选对比度与无闪烁图表过渡动效。',
    highlight: true,
    items: [
      {
        category: 'feat',
        text: '新增「外聘网」驻外与出海招聘平台全闭环：支持账号/手机/微信登录、大洲-子区-国家三级联动地区选择（最多 30 项与自定义城市同步）、自选期望与在线简历只读同步、一键单岗/批量投递及「面试与 Offer」进展同步；外币薪资与海外地点自动与国内行情大盘隔离，内置 0-Key 驻外防坑红线提示',
      },
      {
        category: 'feat',
        text: '上线 5 平台受控「批量确认打招呼/投递」：在 Boss 直聘、智联招聘、猎聘、51job、外聘网岗位列表勾选多岗后，可在确认弹窗逐条复核再按低风控单次上限串行发出，自动识别跨平台已投、红线与停招岗，并支持按平台自定义单次上限',
      },
      {
        category: 'feat',
        text: '新增投后「沟通回复参谋」「拒岗洞察」与每日「跟进简报」：在「面试与 Offer」提供 0-Key 模板与 AI 零编造回复参考，自动归纳主动忽略与投后沉默/拒绝原因分布，并支持在「消息推送」按日汇总投后跟进简报',
      },
      {
        category: 'feat',
        text: '新增各平台岗位池「水位闸（防积压）」与设置页「减弱图表与数据过渡动效」开关：待看岗位积压超限时自动暂停定时巡检、清理后自动恢复；行情切换默认保留温和的柱形变形与数字滚动（不受系统动画设置影响），也可一键切回秒切',
      },
      {
        category: 'ui',
        text: '升级市场行情双平台复选对比度与无闪烁过渡体验：选中平台以平台色描边与实心勾选徽章高亮、未选平台灰阶虚线弱化，切换平台或求职方向时就地平滑刷新、跨查询失败明确告警重试；同步完成 6 平台 10 维评分归一化与行情分桶',
      },
      {
        category: 'improve',
        text: '清晰展示批量打招呼按钮计数（本次 N · M 可投）与表头全选半选态，仅选跨平台已投/红线岗仍可进入确认弹窗手选；「面试与 Offer」筛选单平台空态时「立即同步」仅同步当前平台并复用登录与冷却校验；优化侧边栏平台收纳、窄屏布局并补充安全政策 SECURITY.md（感谢 PR #8）',
      },
      {
        category: 'fix',
        text: '加固商业平台元数据抽取、原子详情配额与结构化投递熔断；升级外聘网地区结构化层级匹配，杜绝东南亚/南亚/西亚/澳新串区、国内含「中欧」误判海外、自定义城市扩大为整国及港澳台业务词误判工作地',
      },
    ],
  },
  {
    version: '1.1.6',
    date: '2026-12-08',
    title: '免登录央国企招聘平台、国产模型原生联网背调与首次免责声明',
    summary:
      '新增免登录第 5 平台「央国企招聘」（含官方源聚合、外部招聘表导入与公告附件 0-Key 筛岗）、国产大模型原生联网背调、跨行业技能词库透明化管理、首次启动使用须知与免责声明弹窗，以及学历红线分级评分、轻量聚光灯引导与受限 Windows 桌面端启动防闪退修复。',
    highlight: true,
    items: [
      {
        category: 'feat',
        text: '新增免登录「央国企招聘」平台：内置国聘网、24365、省市国资委公告与央企/银行官网直连源，纯 HTTP 低频巡检不占浏览器、零账号风控；支持外部 Excel/CSV 招聘表导入、公告附件按个人学历/专业/城市 0-Key 一键筛岗、劳务派遣排雷与报名截止倒计时提醒',
      },
      {
        category: 'feat',
        text: '打通国产大模型原生联网背调：支持通义千问、智谱 GLM、Kimi 等主流模型直接启用原生联网查证公司近况，无需额外配置第三方搜索 API Key',
      },
      {
        category: 'feat',
        text: '上线跨行业技能词库透明化管理：在设置页开放内置技能与能力词库查看、按行业分组折叠、开关与自定义增删',
      },
      {
        category: 'feat',
        text: '新增首次启动「使用须知与免责声明」弹窗：清晰告知个人永久免费与防倒卖受骗、岗位核实与平台合规边界，确认状态本地持久化记忆，并可在「关于与更新」随时回看',
      },
      {
        category: 'improve',
        text: '上线学历硬门槛分级评分（自动读取个人学历并区分高一档/跨两档风险），收紧岗位列表顶部筛选栏并消除表格多余横向滚动条',
      },
      {
        category: 'ui',
        text: '五大招聘平台标识统一升级为原创无边框粗体单字标（直 / 智 / 猎 / 51 / 央）并移除第三方静态 Logo 图片，采用原生字体自适应渲染，提升侧边栏、总览优先推荐与「面试与 Offer」列表的小尺寸清晰度',
      },
      {
        category: 'ui',
        text: '在央国企首次上手、商业平台纯采集保护、公告筛岗与面试情报回填上线轻量一次性聚光灯引导，并重构设置页与「关于与更新」窗口体验',
      },
      {
        category: 'fix',
        text: '修复受限 Windows 环境下托盘图标初始化失败导致桌面壳闪退（0xc0000409）的问题（PR #1）：无托盘时降级运行、关闭主窗口直接优雅退出并落盘日志；同时修复弹窗下拉遮挡并加固央国企公网重定向、分页、多表导入与截止提醒并发安全',
      },
    ],
  },
  {
    version: '1.1.5',
    date: '2026-12-05',
    title: '简历发送前脱敏核对、平台动态视觉升级与桌面关闭询问',
    summary:
      '新增本地简历上传发送前脱敏核对弹窗、桌面端关闭窗口轻量询问与外观设置，升级「面试与 Offer」四平台 Logo 辨识度，默认开启低频后台定时沟通拉取并修复顶栏标签切换跳动。',
    highlight: true,
    items: [
      {
        category: 'feat',
        text: '本地上传简历改为先在本机提取，支持在「发送前核对弹窗」逐字检查、删改脱敏正文后再确认交由 AI 整理；完整保留长简历原文、避免误带已删旧项目块，并防旧预览覆盖新版编辑',
      },
      {
        category: 'feat',
        text: '新增桌面端关闭窗口轻量询问弹窗（可选择最小化到托盘或直接退出，并记住偏好），支持在「设置 → 外观与隐私」随时修改',
      },
      {
        category: 'ui',
        text: '「面试与 Offer」平台动态接入四平台独立 Logo 与左侧品牌色条，收口顶部平台筛选与同步卡片（移除重复筛选条），按真实时间戳计算消息新鲜度',
      },
      {
        category: 'improve',
        text: '优化新手向导第 3 步异步简历同步与多方向 AI 填充体验：默认聚焦前 3 个方向、重试兜底方向支持覆盖前确认与按方向合并结果，离开向导仍可在后台继续',
      },
      {
        category: 'improve',
        text: '沟通进展自动拉取默认开启低频后台定时更新（默认 60 分钟间隔，活跃时段 08:00-23:00，仅巡检已在线会话、绝不唤醒休眠平台），已手动保存过配置的老用户不受影响',
      },
      {
        category: 'fix',
        text: '加固猎聘与 51job 扫码登录稳定性及单平台退出时的 Cookie 精准隔离；修复默认窗口宽度下「简历中心」「面试与 Offer」切换顶栏标签时的水平跳动并精简重复按钮',
      },
    ],
  },
  {
    version: '1.1.4',
    date: '2026-12-05',
    title: '新手向导、薪资设置与桌面主题优化',
    summary:
      '新增「大肥鱼」主题，改善初次启动、平台同步和求职方向的薪资设置，修复新手向导中 API Key 保存问题。',
    highlight: true,
    items: [
      {
        category: 'feat',
        text: '新增「大肥鱼」主题，桌面标题栏随主题同步切换',
      },
      {
        category: 'fix',
        text: '修复新手向导先填写 API Key 再修改接口地址时，密钥可能丢失的问题。切换到其他服务商时会提示确认',
      },
      {
        category: 'improve',
        text: '新手向导按所选方向快速扫描。同步平台期望时保护已设置的底薪，支持只设薪资上限或下限的筛选与评分',
      },
      {
        category: 'fix',
        text: '修复首次启动时的设置异常、切换页面后同步提示卡住，以及未保存的设置被同步覆盖的问题',
      },
      {
        category: 'improve',
        text: '受控浏览器打开职位原页失败时提供回退。遇到弹窗拦截，可按提示手动打开',
      },
    ],
  },
  {
    version: '1.1.3',
    date: '2026-12-04',
    title: '平台登录识别、求职方向自动刷新与采集设置优化',
    summary:
      '修复 51job 登录识别与 Boss 直聘已保存凭证的误提示。平台同步完成后自动更新方向列表，跨平台关键词附带来源标识。',
    highlight: true,
    items: [
      {
        category: 'fix',
        text: '修复 51job 扫码后登录状态未及时更新（同步加固猎聘、智联实时 URL 探测），以及 Boss 直聘错误显示「已保存凭证」的问题',
      },
      {
        category: 'improve',
        text: '平台登录后展示「正在同步自选方向」过渡加载态，同步完成自动刷新总览主页、新手向导、各平台工作台与求职意向页，并保留未保存的设置',
      },
      {
        category: 'ui',
        text: '各平台工作台显示本平台已启用的采集方向，其他平台导入的关键词在「关键词补搜方向」以带图标平台来源徽章清晰标明归属',
      },
      {
        category: 'fix',
        text: '清理全四平台出厂默认城市与未使用的出厂示例方向，改善猎聘城市识别和向导空白方向地点补齐，同时保留已设置的城市',
      },
      {
        category: 'improve',
        text: 'Boss 直聘分别提示本轮和每日详情采集上限，并说明如何从断点继续采集',
      },
      {
        category: 'fix',
        text: '修复扫描运行期间保存配置无响应、切换平台卡界面与平台 Logo 卡加载问题（Cookie 同步非阻塞、进度 SSE 按需连接与静态资源强缓存）',
      },
      {
        category: 'feat',
        text: '职位原页与沟通回复链接优先在择栖已登录的受控浏览器中打开，免重新登录即可直接浏览与聊一聊',
      },
    ],
  },
  {
    version: '1.1.2',
    date: '2026-12-03',
    title: '四平台自选方向、收藏与在线简历只读同步 · 新手 5 步上手向导与采集风控护栏',
    summary:
      '打通 Boss直聘、智联招聘、猎聘、51job 全四平台自选求职方向、收藏职位与在线简历单向只读同步，上线 90 秒新手 5 步上手向导、在线简历体检与「个人优势」改写，并全面加固采集上限护栏与数据防污染边界。',
    highlight: true,
    items: [
      {
        category: 'feat',
        text: '全四平台（Boss / 智联 / 猎聘 / 51job）支持单向只读同步「平台自选求职方向」「平台收藏职位」与「平台在线简历」，同名方向自动跨平台归并，绝不反向修改平台账号',
      },
      {
        category: 'feat',
        text: '新增总览主页「5 步上手向导」（0 岗新用户专注首屏 + 老用户居中弹框），串联 API 配置（可 0-Key 跳过）、扫码登录同步、简历智能填充、15 秒偏好问卷与一键开扫',
      },
      {
        category: 'feat',
        text: '简历中心新增「在线简历实战工具」：支持在线简历与本地母版一致性体检、缺失技能/成果对比清单、HR 首屏 150 字「个人优势」零编造改写，以及在线简历更新自动联动旧 AI 报告刷新',
      },
      {
        category: 'improve',
        text: '升级采集安全护栏与行情客观性：提供 3 档采集强度预设、单轮/每日详情总桶共享、连续验证自动熔断保护，行情大盘支持按「全部来源 / 仅市场搜索（客观）/ 仅平台推荐」一键分流',
      },
      {
        category: 'fix',
        text: '加固跨平台同步与沟通降噪边界：仅凭可信完整快照执行方向/收藏对账、过滤账号公告与 404 样板防污染、恢复普通职业词未读回复保护、完善键盘无障碍菜单并修复总览问候语水合提示',
      },
    ],
  },
  {
    version: '1.1.1',
    date: '2026-12-01',
    title: '「查 · 择 · 研」全闭环正式版 · 简历中心、多轨意向、动态重评与安全自更新',
    summary:
      '全面落地简历档案中心、多方向求职意向调度、跨 4 平台全行业行情大盘、个人级多通道推送、一手情报回填重评、谈薪与多 Offer 决策台，以及 Windows 便携版签名自更新器。',
    items: [
      {
        category: 'feat',
        text: '上线「简历中心」双区管理：支持 PDF / DOCX / MD / TXT 本地提取与增强隐私脱敏、无限份原版母版库、PDF/Markdown 一键渲染高清 Boss 图片简历，以及自动落库的零编造 AI 岗位优化建议看板',
      },
      {
        category: 'feat',
        text: '「求职意向」升级为多方向调度中枢（Job Track）：单账号支持同时追踪多个求职方向，独立绑定母版简历、薪资权重与平台开关，同平台严格串行轮转防风控，新增全行业词库、应届/校招实习预设与现东家防撞提示',
      },
      {
        category: 'feat',
        text: '上线独立「市场行情」跨 4 平台聚合大盘与跨行业技能提取引擎：支持去重薪资分位（P25/中位数/P75）、低样本置信提示与按求职方向隔离透视，彻底消除跨方向行情噪音',
      },
      {
        category: 'feat',
        text: '新增「消息推送」个人级多通道中心（邮箱 SMTP / Bark / PushPlus / Server酱 / 企微 / 飞书 / 钉钉 / 通用 Webhook），支持高分即时触达与每日定时简报双节奏守护及隐私静默模式',
      },
      {
        category: 'feat',
        text: '上线「面试与 Offer」动态研判闭环：支持回填 HR 聊天与面试一手情报触发 AI 增量重评（点亮未知维度并展示 Score Diff 变化对比），配套谈薪议价参考卡、有效时薪测算与多 Offer 横向决策对比台',
      },
      {
        category: 'improve',
        text: '内置 Windows 便携桌面端安全自更新器（Ed25519 数字签名校验、按组件差量热更、升级前 SQLite 热备与失败自动回滚），并确立 PolyForm Noncommercial 1.0.0 许可与分发合规文件',
      },
    ],
  },
  {
    version: '1.1.0',
    date: '2026-11-28',
    title: 'Phase 5 · 四平台统一决策工作台与跨平台指挥台',
    summary: '完成 Boss 直聘、智联招聘、猎聘与 51job 全 4 平台统一 80/20 决策工作台升级、定时监控调度与跨平台行动指挥中心收口。',
    items: [
      {
        category: 'feat',
        text: '上线统一多平台决策框架（CanonicalJob + PlatformJobAdapter + 共享 4-Tab 工作台），智联招聘、猎聘、51job 全面接入 10 维量化评分、市场大盘、AI 参谋与投后漏斗',
      },
      {
        category: 'feat',
        text: '全平台统一「默认纯采集、绝不自动群投」双保险机制，新增跨平台浏览器防抢占互斥调度、持久化日额度预算与单岗/批量三态精确回执核验',
      },
      {
        category: 'feat',
        text: '升级总览主页为全 4 平台行动指挥中心，支持跨平台优先队列公平排位、同公司/同岗位重复投递预警、多平台快扫/登录/停止与单岗投递确认',
      },
      {
        category: 'improve',
        text: '求职偏好中心新增「一键同步至全部 4 个平台」，保留各平台自动投递开关与风控暂停态；支持跨平台缺行业字段无歧义共享公开背调缓存，同时严格隔离个人人工背调备注与主体版本',
      },
      {
        category: 'fix',
        text: '加固多平台同自增 ID 抽屉与跟进状态隔离、AI 队列跨平台活动任务保底显示，以及 51job/猎聘/智联身份核验、二次确认与零份回执防误判',
      },
    ],
  },
  {
    version: '1.0.0',
    date: '2026-11-27',
    title: '品牌焕新正式版 · 择栖 ZeQi',
    summary: '完成从自动化投递脚本向「AI 求职情报与决策工作台」的全面蜕变，启用全新东方韵味品牌标识与版本迭代体系。',
    items: [
      {
        category: 'ui',
        text: '启用全新品牌「择栖 (ZeQi)」与 Slogan「良禽择善木而栖」，上线原创东方韵味「墨羽栖枝」SVG 徽标与双主题自适应 Favicon',
      },
      {
        category: 'ui',
        text: '上线全新默认旗舰皮肤「宋瓷天青」（与「经典冷灰 / 深邃冷炭」整合为三态切换），内置侧边栏去底水墨瑞鹤祥云、微篆印章评级、青绿 10 维雷达、青绿舆图滤镜与墨玉磨砂 Tooltip',
      },
      {
        category: 'feat',
        text: '建立前后端统一版本源（/api/health 实时返回构建版本与时间）及侧边栏可点击版本迭代日志弹窗，支持新版本提醒与前后端版本一致性检测',
      },
      {
        category: 'ui',
        text: '统一全站深色磨砂 Tooltip 并完成界面降噪收纳，提升高频决策信息密度',
      },
      {
        category: 'fix',
        text: 'HR 活跃度评分改为 7 日自然阶梯衰减，修复复扫场景下观测时间刷新问题',
      },
    ],
  },
  {
    version: '0.4.0',
    date: '2026-11-27',
    title: 'Phase 4 · 投递全周期闭环与零编造简历精修',
    summary: '打通投递后全链路漏斗追踪、零编造逐岗简历精修与联网背调引用分类。',
    items: [
      {
        category: 'feat',
        text: '新增平台无关的投递后状态追踪器（Pipeline）与总览/参谋双漏斗视图，支持岗位列表按跟进阶段筛选',
      },
      {
        category: 'feat',
        text: '新增零编造逐岗简历精修引擎与 Markdown 一键导出，针对目标 JD 重构真实经历亮点',
      },
      {
        category: 'improve',
        text: '精简原生联网搜索配置、自动分类引用来源，并支持维护公司个人背调笔记与并发状态加固',
      },
    ],
  },
  {
    version: '0.3.0',
    date: '2026-11-26',
    title: 'Phase 3 · AI 深度背调与参谋作战台',
    summary: '构建独立的 AI 深度分析流水线与 Boss AI 参谋视图，打破公司与岗位黑盒。',
    items: [
      {
        category: 'feat',
        text: '上线 Boss AI 参谋标签页：支持 10 维圆形雷达图、证据覆盖率显式标注与两阶段面试反问/备战指南',
      },
      {
        category: 'feat',
        text: '接入原生联网查证、自定义提示词模板，以及 AI 队列 SSE 实时进度与打招呼前二次确认',
      },
      {
        category: 'improve',
        text: '加固 AI 网关 Key 隔离、配额并发控制、公司背调缓存隔离与 UI 状态安全',
      },
    ],
  },
  {
    version: '0.2.0',
    date: '2026-11-26',
    title: 'Phase 2 · 市场情报大盘与总览指挥中心',
    summary: '让监控样本沉淀为直观的市场行情大盘、地理位置聚类与岗位新鲜度追踪。',
    items: [
      {
        category: 'feat',
        text: '上线平台无关「总览主页」行动指挥中心，支持多平台登录态 SSE 实时同步',
      },
      {
        category: 'feat',
        text: '升级市场情报大盘（职级分层、真实薪资分位、高频技能词对比、行业下钻）与岗位聚类地图（0-Key 兜底 + 可选高德缓存）',
      },
      {
        category: 'improve',
        text: '新增岗位新鲜度维度、复扫变化追踪、基线区分与双层低风控 Boss 复扫机制',
      },
    ],
  },
  {
    version: '0.1.0',
    date: '2026-11-25',
    title: 'Phase 1 · 量化评分与精准监控底座',
    summary: '奠定个人求职偏好主控、多维规则量化评分与低风控增量监控架构。',
    items: [
      {
        category: 'feat',
        text: '新增 4 步卡片式求职偏好问卷与 9→10 维十星量化规则评分引擎，权重调整毫秒级 0-Token 重算',
      },
      {
        category: 'feat',
        text: '上线 Boss 增量监控调度、自动打招呼开关、企业微信汇总推送与单岗精准投递',
      },
      {
        category: 'improve',
        text: '支持本地 JDK 21、可选 AI 代理、一键可见 Chrome 登录触发与 Windows 双击启动脚本',
      },
    ],
  },
]

export function formatVersionTag(version?: string | null): string {
  const clean = (version || BRAND.version).trim()
  return clean.startsWith('v') || clean.startsWith('V') ? clean : `v${clean}`
}
