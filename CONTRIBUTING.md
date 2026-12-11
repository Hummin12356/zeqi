# 贡献指南（Contributing to ZeQi）

感谢你关注 **择栖（ZeQi）**。本仓库源码公开，非常欢迎提交 Bug 反馈、功能建议、招聘平台页面选择器修复以及代码改进（Pull Request）。

---

## 一、参与方式

1. **反馈问题与建议（Issue）**：
   - 优先使用仓库提供的 Issue 模板反馈问题或提出建议；
   - 如遇平台页面改版导致采集/解析异常，请附上脱敏后的日志片段（切勿包含个人简历、Cookie、手机号或 API Key）。
2. **提交代码改进（Pull Request）**：
   - Fork 本仓库并基于 `main` 创建特性/修复分支，Pull Request 请提交到官方仓库 `banbanzhige/zeqi` 的 `main` 分支（请勿误提到个人 Fork 仓库，否则维护者不会收到通知）；
   - 如关联已有 Issue：仅当本 PR **完整解决**该 Issue 时在描述中写明 `Closes #Issue编号`（合并后自动关闭）；若只推进其中一部分，请仅写 `#Issue编号` 留作引用；
   - 保持改动聚焦，遵守择栖的核心产品原则与架构不变量：
     1. **默认纯采集不乱投**：不新增未经用户确认的自动投递、自动沟通或任何平台账号写操作；对招聘平台一律单向只读同步，不改动用户原账号数据；
     2. **先脱敏再外发**：简历、薪资底线、公司备注与面试记录仅存本机，调用外部大模型或推送 Webhook 前必须先经过本地脱敏；
     3. **敏感文件不入库**：数据库（`db/`、`*.db`）、浏览器登录态（`browser-data*/`、`browser-ui-data/`）、Cookie、API Key、简历原文与本机绝对路径一律不得提交；
     4. **严守零编造**：AI 生成的简历改写建议、面试反问、沟通草稿与背调结论必须基于用户真实经历与可核验证据，缺证据诚实标注未知，严禁凭空编造；
     5. **0-Key 可用与隐私遮蔽**：规则评分、采集、行情与推送等基础能力须在未配置大模型 API Key 时独立可用；前端新增展示简历、薪资、公司备注或密钥的区域须适配全局 `Alt + P` 隐私遮蔽（`privacy-mask` / `privacy-mask-strong`）；
     6. **平台解耦与轻量克制**：新增通用决策能力优先基于平台无关抽象；监控复扫老岗严禁修改 `updated_at`；新增个人业务表严禁加入 `scripts/BuildCleanTemplateDb.java` 的模板库白名单；避免引入重量级第三方依赖，保护便携包体积。
   - 提交前运行最小验证清单（与 `.github/workflows/ci.yml` 保持一致）：
     - 后端单测：`.\gradlew.bat test -x buildFrontend --offline --no-daemon`（Linux/macOS 用 `./gradlew`；首次构建或 CI 不带 `--offline` 以拉取依赖）
     - 前端类型检查与静态构建（CI 门禁）：`cd front && node node_modules/typescript/bin/tsc --noEmit && node node_modules/next/dist/bin/next build`
     - 前端 Lint（建议自查，CI 当前未启用）：`cd front && node node_modules/eslint/bin/eslint.js .`
     - 桌面壳单测（如涉及 `desktop/`）：`cd desktop/src-tauri && cargo test --offline`（首次构建不带 `--offline`，CI 在 Windows runner 上执行 `cargo test`）

---

## 二、任务认领流程

如果你想直接参与开发，可按以下流程从仓库开放的任务中认领：

1. **挑选任务**：
   - 查看仓库置顶的「任务认领清单」Issue，或按标签筛选开放任务：
     - 认领状态：`good first issue`（新手友好 / 低耦合）、`help wanted`（欢迎认领）、`research`（方案调研 / RFC）、`claimed`（已认领，请勿重复开工）
     - 模块归属：`area/frontend`、`area/backend`、`area/desktop`、`area/platform-adapter`、`area/infra`、`area/docs`
     - 预估体量：`size/S`（几小时内）、`size/M`（1~3 天）、`size/L`（建议先对齐方案）
2. **先留言确认并自报预计完成日期（防撞车 & 便排期）**：
   - 在目标 Issue 下留言认领，并**自行预估一个提交 Draft PR / 完成的日期（ETA）**；对于 `size/M` 及以上任务，顺带用 3~5 句话简述实现思路或本机验证环境（参考下方模板）：
     ```text
     认领本任务：
     - 预计提交 Draft PR / 完成日期：YYYY-MM-DD（如临时有变动会提前同步）
     - 简要思路 / 本机测试环境：……
     - 已阅读 CONTRIBUTING.md，承诺自行完成本地测试并附验证截图/日志
     ```
   - 待维护者确认并将该 Issue **分配（Assign）给你**、打上 `claimed` 标签后再开始编码，避免多人撞车或方向偏差。
3. **自测责任与跟进到底（核心要求）**：
   - **谁认领、谁自测**：提交 PR 前须在本地跑通对应端的自动化测试与静态构建检查，不接受未经本地运行验证的半成品；
   - **附验证证据**：新增业务逻辑须补充对应单元测试；前端/UI 改动须在 PR 中附 1~2 张脱敏截图（含亮/暗色或 `Alt + P` 遮蔽核验）；Docker、macOS 或平台调研类任务须附真机/容器实测日志或命令输出；
   - **跟进至合入**：中大型任务鼓励早开 **Draft PR** 对齐骨架；提交 PR 后请对 Review 意见负责并跟进修改直到合入（如临时无暇收尾也请提前说明）。
4. **体面延期与自动释放**：
   - 开源贡献均利用业余时间，如在预计日期前临时繁忙，**提前在 Issue 留言即可顺延或主动释放，完全不会影响后续参与**；
   - 若认领后超过 **3 天**无进一步思路同步，或超过自报预计日期（未报日期按 `size/S` 7 天、`size/M` 及以上 14 天）仍未提交 Draft PR 且无进展说明，维护者会在 Issue 中 `@` 提醒一次；48 小时内无响应将取消分配并移除 `claimed` 标签，重新开放给其他贡献者。
5. **合并与致谢**：
   - PR 通过 CI 与代码审查合入后，我们会在对应版本的更新日志与 GitHub Release Notes 中署名致谢贡献者。

---

## 三、本地最小开发环境搭建

择栖由 Java 后端、Next.js 前端与可选的 Windows Tauri 桌面壳组成。**你可以只准备改动涉及的最小环境，无需一开始把全套工具链全部配齐**：

### 1. 基础环境要求

- **后端**：JDK 21（推荐配置 `JAVA_HOME`）
- **前端**：Node.js 20.9+（启用 `corepack` / `pnpm`）
- **浏览器采集调试（可选）**：本机已安装 Chrome / Edge / Chromium
- **桌面壳（仅修改 `desktop/` 时需要）**：Rust 工具链（`cargo`）与 Windows MSVC 构建工具；**只改前端或后端完全不需要安装 Rust**

### 2. 准备初始脱敏空库与依赖

1. **初始空库**：从 [Releases 页面](https://github.com/banbanzhige/zeqi/releases) 下载最新便携包，取出其中的脱敏模板库 `app/template/zeqi.db`，复制到本地 `db/zeqi.db`（`db/` 已被 `.gitignore` 忽略，请勿手动强行提交）。
2. **前端依赖**（涉及前端开发或构建时）：
   ```bash
   cd front
   corepack pnpm install --frozen-lockfile
   ```
3. **Patchright 驱动**（仅在本地需要实际拉起浏览器采集时执行；首次需联网）：
   - Windows：`.\gradlew.bat installPatchrightDriver`
   - macOS / Linux：`./gradlew installPatchrightDriver`

### 3. 按改动范围启动

- **只跑后端单元测试（最轻，无需启动浏览器或前端）**：
  - 全量单测：`.\gradlew.bat test -x buildFrontend --no-daemon`（macOS / Linux 用 `./gradlew`；依赖已缓存后可加 `--offline`）
  - 指定单个测试类：`.\gradlew.bat test --tests "com.zeqi.xxxTest" -x buildFrontend --offline --no-daemon`
- **只改前端（推荐热更新开发）**：
  1. 先启动后端 API（Windows 运行 `.\start-local.ps1` 或 `.\gradlew.bat bootRun`，macOS / Linux 运行 `./gradlew bootRun`，默认监听 `http://127.0.0.1:9527`）；
  2. 新开终端在 `front/` 目录运行 `corepack pnpm dev`，访问 `http://127.0.0.1:6866`（自动对接本地 `9527` 后端接口）。
- **验证嵌入后端的完整静态页面**：
  - 仓库默认不提交编译后的静态产物；如需直接通过 `http://127.0.0.1:9527` 访问完整页面，先在根目录执行 `.\gradlew.bat buildFrontend -PrebuildFrontend`（macOS / Linux 用 `./gradlew`）将前端静态产物拷贝至后端资源目录，再启动后端。
- **修改桌面壳（`desktop/`）**：
  - 进入 `desktop/src-tauri/` 运行 `cargo test`；前端和后端无需改动时可跳过。

---

## 四、贡献者许可协议（Contributor License Agreement）

为保证项目在现行许可（PolyForm Noncommercial License 1.0.0）及未来可能的版本演进、商业双授权或增值发行中保持清晰的知识产权归属，在你向本仓库提交 Pull Request、补丁或其他贡献（以下简称“贡献”）时，即表示你确认并同意：

1. **原创与合法权属**：你的贡献为你本人原创，或你已获得充分授权可以依法提交，不侵犯任何第三方知识产权。
2. **授权范围**：你保留对你所提交贡献的著作权；同时，你向项目版权人 **banbanzhige** 授予一项永久的、全球范围的、非排他的、免费的、不可撤销的著作权与专利许可，允许版权人使用、复制、修改、公开展示、分发、再许可你的贡献，包括在 **PolyForm Noncommercial License 1.0.0** 以及项目未来可能采用的其他开源协议或商业许可下随择栖（ZeQi）一并发布。
3. **无担保提供**：除非适用法律另有规定，你的贡献按“现状”提供，不附带任何明示或默示担保。

如果你不同意上述贡献条款，请勿提交 Pull Request（但仍欢迎通过 Issue 反馈使用问题或建议）。
