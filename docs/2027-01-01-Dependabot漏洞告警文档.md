# SteadTrack Dependabot 漏洞告警文档

| 项 | 内容 |
|---|---|
| 仓库 | `sander-i/steadtrack`（默认分支） |
| 告警来源 | GitHub Dependabot Alerts API（`state=open`） |
| 数据快照 | 2027-01-01 08:18 PST（2027-01-01 16:18 UTC） |
| 告警总数 | 7 个未关闭告警：高危 1 个、中危 4 个、低危 2 个 |
| 涉及生态 | npm 6 个（均为 `development` 依赖，清单 `frontend/package-lock.json`）；Maven 1 个（`runtime` 依赖，清单 `backend/pom.xml`） |
| 本地当前版本 | `minimatch@11.0.10`、`minimatch@10.2.6`（2 处嵌套）、`minimatch@5.1.9`、`glob@13.0.7`、`jjwt-impl@0.12.6` |

## 1. 告警总览

| 告警 | 级别 | 生态 / 包 | 当前受影响版本 | 漏洞编号 | 漏洞摘要 | 修复版本 |
|---|---|---|---|---|---|---|
| [#1](https://github.com/sander-i/steadtrack/security/dependabot/1) | 高危 | Maven / `io.jsonwebtoken:jjwt-impl` | `0.12.6` | CVE-2026-142242 / GHSA-j78m-9g88-c867 | JWE 解压无上限导致内存耗尽（DoS） | 暂无（`<= 0.13.0` 均受影响） |
| [#2](https://github.com/sander-i/steadtrack/security/dependabot/2) | 中危 | npm / `minimatch` | `10.2.6`（嵌套 2 处） | CVE-2026-118764 / GHSA-g3hv-75wg-m249 | `globparts` 放大导致 CPU/内存 DoS | `11.0.1` |
| [#3](https://github.com/sander-i/steadtrack/security/dependabot/3) | 中危 | npm / `glob` | `13.0.7` | CVE-2026-137196 / GHSA-qxr8-q827-836c | `ignore` 路径缺少 `braceExpandMax` 限制，可被放大 CPU 消耗 | `14.0.6` |
| [#4](https://github.com/sander-i/steadtrack/security/dependabot/4) | 中危 | npm / `minimatch` | `10.2.6`（嵌套 2 处） | CVE-2026-140006 / GHSA-c859-jr93-m5j4 | `escape()` 结果可能匹配多于或少于字面量 | `11.0.8` |
| [#5](https://github.com/sander-i/steadtrack/security/dependabot/5) | 中危 | npm / `minimatch` | `11.0.10` | CVE-2026-162207 / GHSA-p9q2-3w37-w9wr | `mergeRows()` 反复重算导致编译期 CPU DoS | `11.0.25` |
| [#6](https://github.com/sander-i/steadtrack/security/dependabot/6) | 低危 | npm / `minimatch` | `11.0.10` | CVE-2026-162249 / GHSA-2mvf-44v5-7m6v | `defaults()` 缓存投毒：JSON key 遗漏继承属性 | `11.0.11` |
| [#7](https://github.com/sander-i/steadtrack/security/dependabot/7) | 低危 | npm / `minimatch` | `11.0.10` | CVE-2026-162211 / GHSA-49wm-jrhm-7jr8 | `optionsKey()` 缓存键碰撞导致匹配结果被污染 | `11.0.12` |

## 2. 依赖现状与暴露面

### 2.1 前端 npm 依赖（均为开发依赖，不进入生产镜像）

`frontend/package-lock.json`（lockfileVersion 3）中的实际安装情况：

| 包与版本 | 依赖路径 | 开发/运行时 | 命中告警 |
|---|---|---|---|
| `minimatch@11.0.10` | `eslint@10.16.0`、`@eslint/config-array`、`@typescript-eslint/typescript-estree`、`typescript-eslint` | `dev` | #5、#6、#7 |
| `minimatch@10.2.6` | `@vue/test-utils@2.6.0` → `js-beautify` → `editorconfig` → `minimatch@~10.2.4` | `dev` | #2、#4 |
| `minimatch@10.2.6` | `@vue/test-utils@2.6.0` → `js-beautify` → `glob@13.0.7` → `minimatch@^10.2.2` | `dev` | #2、#4 |
| `minimatch@5.1.9` | `openapi-typescript@7.13.0` → `@redocly/openapi-core`（固定版本） | `dev` | 未命中任何当前告警范围 |
| `glob@13.0.7` | `@vue/test-utils@2.6.0` → `js-beautify` → `glob@^13.0.6` | `dev` | #3 |

暴露面判断：

- 6 个 npm 告警全部是 `devDependencies` 的传递依赖，`frontend` 生产镜像只包含 `dist` 静态资源，不携带 `node_modules`，因此不影响生产运行。
- 风险集中在本地开发、CI 构建、Lint、测试和 OpenAPI 生成阶段；正常构建流程处理的都是仓库内受控文件，攻击者可控输入的前提不成立，实际利用概率低，但依赖仍需收敛以消除告警和供应链噪声。

### 2.2 后端 Maven 依赖（运行时依赖）

- `backend/pom.xml` 定义 `<jjwt.version>0.12.6</jjwt.version>`，在 `steadtrack-common` 中引入 `jjwt-api`、`jjwt-impl`、`jjwt-jackson`，属于运行时依赖。
- 当前唯一解析入口为 `JwtTokenProvider.parse()`：使用 `Jwts.parser().verifyWith(key).build().parseSignedClaims(token)`，只接受 `HS256` 签名 JWS，未配置 `decryptWith` 或 JWE 解密；`JwtAuthenticationFilter` 会把任意 `Authorization: Bearer` 原文交给 `parse()`，未见 token 长度或段数前置校验。
- 因此该高危告警的 JWE 解压路径在当前代码中不是主要业务路径，实际暴露面低于告警级别；但项目依赖版本落在受影响范围，且上游暂无修复版本，需要跟踪并增加输入前置约束。

## 3. 告警明细

### 告警 #1（高危）`io.jsonwebtoken:jjwt-impl` — JWE 解压内存耗尽

- **GitHub 告警**：https://github.com/sander-i/steadtrack/security/dependabot/1
- **漏洞编号**：CVE-2026-142242 / GHSA-j78m-9g88-c867 / CWE-409
- **严重级别**：高危（High），CVSS 3.1 评分 5.9，向量 `CVSS:3.1/AV:N/AC:H/PR:N/UI:N/S:U/C:N/I:N/A:H`
- **生态与清单**：Maven，`backend/pom.xml`，`runtime`
- **当前版本**：`io.jsonwebtoken:jjwt-impl:0.12.6`（`jjwt-api`、`jjwt-jackson` 同版本）
- **受影响范围**：`<= 0.13.0`
- **修复版本**：无（截至快照时间上游未发布修复版本）
- **漏洞说明**：JJWT 至 0.13.0 的 `DefaultJwtParser` 对压缩 JWE 解压无上限。知晓接收方公钥的攻击者可构造极小的 DEF / GZIP 压缩 JWE（使用 RSA-OAEP、RSA1_5 或 ECDH-ES），解压后膨胀到数百 MB，触发 `OutOfMemoryError` 造成拒绝服务，且无需认证。
- **对 SteadTrack 的影响**：`jjwt-impl@0.12.6` 在运行时 classpath 中；但项目只调用 `parseSignedClaims` + `verifyWith(HS256 SecretKey)`，未启用 JWE 解密与压缩载荷。`JwtAuthenticationFilter` 未对 token 做段数或长度预校验，理论上任意 Bearer 字符串仍会进入 JJWT 解析器。
- **处置建议**：
  1. 持续关注 JJWT 上游修复版本，发布后升级 `jjwt.version` 并回归 `JwtTokenProvider` 相关测试。
  2. 在进入 JJWT 前增加前置校验：拒绝非 3 段紧凑 JWS（JWE 为 5 段）以及超长 token，从入口切断 JWE 解压路径。
  3. 在 nginx / 网关层补充请求头大小限制（当前部署配置仅显式设置 `client_max_body_size 2m`，未显式配置 `client_header_buffer_size` / `large_client_header_buffers`）。
- **参考链接**：[NVD](https://nvd.nist.gov/vuln/detail/CVE-2026-142242)、[GHSA](https://github.com/advisories/GHSA-j78m-9g88-c867)、[DefaultJwtParser 源码位置](https://github.com/jwtk/jjwt/blob/0.13.0/impl/src/main/java/io/jsonwebtoken/impl/DefaultJwtParser.java#L567-L591)

### 告警 #2（中危）`minimatch` — globparts 放大导致拒绝服务

- **GitHub 告警**：https://github.com/sander-i/steadtrack/security/dependabot/2
- **漏洞编号**：CVE-2026-118764 / GHSA-g3hv-75wg-m249 / CWE-405
- **严重级别**：中危（Medium），CVSS 评分数据未提供
- **生态与清单**：npm，`frontend/package-lock.json`，`development`
- **当前受影响版本**：`minimatch@10.2.6`（`editorconfig` 与 `glob@13.0.7` 下各一处）
- **受影响范围**：`>= 7.0.0, < 11.0.1`
- **修复版本**：`11.0.1`
- **漏洞说明**：`minimatch` 在 `optimizationLevel >= 2` 时，攻击者可控的 glob 模式会通过 `**/../` 在 `firstPhasePreProcess()` 中反复克隆并追加 `globParts` 条目，随后 `secondPhasePreProcess()` 对条目做两两比较（O(n²)），造成 CPU 与内存消耗放大。
- **对 SteadTrack 的影响**：受影响版本仅存在于 `@vue/test-utils` → `js-beautify` → `editorconfig` / `glob` 的开发依赖链，生产不加载；正常构建和测试不接收外部用户提供的 glob 模式，实际风险低。
- **处置建议**：将嵌套的 `minimatch@10.2.6` 提升到 `>= 11.0.1`；建议统一到 `11.0.25`，可同时覆盖 #2、#4、#5、#6、#7 全部 `minimatch` 告警。需验证 `editorconfig`、`glob@13` 与 11.x 的兼容性，或同步升级 `glob` / `js-beautify`。
- **参考链接**：[GitHub Advisory](https://github.com/isaacs/minimatch/security/advisories/GHSA-g3hv-75wg-m249)、[NVD](https://nvd.nist.gov/vuln/detail/CVE-2026-118764)、[修复提交](https://github.com/isaacs/minimatch/commit/77a0f5c4b80bdc641c3c930a1d9edf5ad2db57f8)

### 告警 #3（中危）`glob` — `ignore` 模式缺少 `braceExpandMax` 限制

- **GitHub 告警**：https://github.com/sander-i/steadtrack/security/dependabot/3
- **漏洞编号**：CVE-2026-137196 / GHSA-qxr8-q827-836c / CWE-400、CWE-405、CWE-770
- **严重级别**：中危（Medium），CVSS 评分数据未提供
- **生态与清单**：npm，`frontend/package-lock.json`，`development`
- **当前版本**：`glob@13.0.7`
- **受影响范围**：`>= 13.0.5, <= 14.0.5`
- **修复版本**：`14.0.6`
- **漏洞说明**：`glob` 处理 `pattern` 时设置 `braceExpandMax: 10_000`，但 `Ignore` 类构造 `minimatch` 选项时遗漏该限制，回退到 `minimatch` 默认的 `100_000`，并且两条路径都强制 `optimizationLevel: 2`，满足 `minimatch` globparts 放大的前置条件。同一个 `**/..` 放大载荷作为 pattern 会在毫秒级被拒绝，作为 ignore 模式则被接受并消耗大量 CPU（公开复现：`glob@14.0.4` 下 6 ms 拒绝 vs 1,985 ms 接受）。
- **对 SteadTrack 的影响**：`glob@13.0.7` 来自 `@vue/test-utils` → `js-beautify` → `glob` 的开发依赖链，仅在测试/构建工具中使用；只有可控 ignore 模式来自不可信输入时才具备利用条件。
- **处置建议**：升级到 `glob >= 14.0.6`。`js-beautify` 当前声明 `glob@^13.0.6`，可升级 `js-beautify` / `@vue/test-utils` 或通过 `overrides` 提升 `glob`，升级后运行前端测试与构建验证。
- **参考链接**：[GitHub Advisory](https://github.com/isaacs/node-glob/security/advisories/GHSA-qxr8-q827-836c)、[NVD](https://nvd.nist.gov/vuln/detail/CVE-2026-137196)、[修复发布 v14.0.6](https://github.com/isaacs/node-glob/releases/tag/v14.0.6)

### 告警 #4（中危）`minimatch` — `escape()` 输出与字面量不匹配

- **GitHub 告警**：https://github.com/sander-i/steadtrack/security/dependabot/4
- **漏洞编号**：CVE-2026-140006 / GHSA-c859-jr93-m5j4 / CWE-116
- **严重级别**：中危（Medium），CVSS 3.1 评分 5.4，向量 `CVSS:3.1/AV:N/AC:L/PR:L/UI:N/S:U/C:L/I:L/A:N`
- **生态与清单**：npm，`frontend/package-lock.json`，`development`
- **当前受影响版本**：`minimatch@10.2.6`（`editorconfig` 与 `glob@13.0.7` 下各一处）
- **受影响范围**：`>= 7.4.0, <= 11.0.7`
- **修复版本**：`11.0.8`
- **漏洞说明**：`minimatch.escape()` 声称输出只匹配字面字符串，但多类输入破坏契约：开头的 `!` 未转义会变成取反模式；开头的 `#` 未转义会变成注释模式（匹配不到自身）；转义反斜杠与花括号组合时被 brace expansion 还原为通配符；`windowsPathsNoEscape + magicalBraces` 下花括号被字符类包裹后仍被展开。依赖 `escape()` 做允许/拒绝列表判断的应用可能被绕过或误伤。
- **对 SteadTrack 的影响**：受影响版本仅在开发依赖链中，项目源码未调用 `minimatch.escape()` 处理不可信文件名或过滤决策，实际利用面很小。
- **处置建议**：将嵌套 `minimatch@10.2.6` 提升到 `>= 11.0.8`（建议 `11.0.25`），与告警 #2 一并处理。
- **参考链接**：[GitHub Advisory](https://github.com/isaacs/minimatch/security/advisories/GHSA-c859-jr93-m5j4)、[NVD](https://nvd.nist.gov/vuln/detail/CVE-2026-140006)、[修复提交](https://github.com/isaacs/minimatch/commit/784603e09641970d2ba2caf8c73a95d1015cc67d)

### 告警 #5（中危）`minimatch` — `mergeRows()` 超线性编译期 CPU DoS

- **GitHub 告警**：https://github.com/sander-i/steadtrack/security/dependabot/5
- **漏洞编号**：CVE-2026-162207 / GHSA-p9q2-3w37-w9wr / CWE-407
- **严重级别**：中危（Medium），CVSS 3.1 评分 5.9，向量 `CVSS:3.1/AV:N/AC:H/PR:N/UI:N/S:U/C:N/I:N/A:H`
- **生态与清单**：npm，`frontend/package-lock.json`，`development`
- **当前版本**：`minimatch@11.0.10`（根级 `node_modules/minimatch`）
- **受影响范围**：`>= 11.0.0, < 11.0.25`
- **修复版本**：`11.0.25`
- **漏洞说明**：默认选项下 `Minimatch.mergeRows()` 在逐列循环中反复调用 `#mergeKeys()` 重算完整前后缀键矩阵，单个约 6.5 KB 的构造模式即可同步阻塞 Node.js 事件循环约 3.76 秒，且超过缓存权重后重复调用都会重新付出编译开销，随模式参数呈超线性增长。
- **对 SteadTrack 的影响**：`minimatch@11.0.10` 由 ESLint / TypeScript ESLint 引入，只在开发与 CI 阶段运行；生产镜像不包含 Node 工具链。正常 lint 只编译仓库自有配置模式，风险低。
- **处置建议**：将根级 `minimatch` 从 `11.0.10` 升级到 `11.0.25`（满足 ESLint 等的 `^11.0.5` 范围），可同时消除 #5、#6、#7。
- **参考链接**：[GitHub Advisory](https://github.com/isaacs/minimatch/security/advisories/GHSA-p9q2-3w37-w9wr)、[NVD](https://nvd.nist.gov/vuln/detail/CVE-2026-162207)、[修复发布 v11.0.25](https://github.com/isaacs/minimatch/releases/tag/v11.0.25)

### 告警 #6（低危）`minimatch` — `defaults()` 缓存投毒（继承选项遗漏）

- **GitHub 告警**：https://github.com/sander-i/steadtrack/security/dependabot/6
- **漏洞编号**：CVE-2026-162249 / GHSA-2mvf-44v5-7m6v / CWE-1321
- **严重级别**：低危（Low），CVSS 3.1 评分 3.7，向量 `CVSS:3.1/AV:N/AC:H/PR:N/UI:N/S:U/C:N/I:L/A:N`
- **生态与清单**：npm，`frontend/package-lock.json`，`development`
- **当前版本**：`minimatch@11.0.10`
- **受影响范围**：`>= 11.0.6, <= 11.0.10`
- **修复版本**：`11.0.11`
- **漏洞说明**：`minimatch.defaults()` 返回的函数在选项含 `__proto__` 且包含走 JSON key 分支的选项时，`optionsKey()` 生成的键会遗漏 `copyOptions()` 实际交给匹配器的继承选项，导致模块级缓存被投毒；后续同模式独立调用可能拿到与自身请求选项不一致的匹配器（如区分大小写请求拿到不区分大小写的匹配器），但不会修改 `Object.prototype`。
- **对 SteadTrack 的影响**：仅存在于 ESLint 相关开发工具链；利用需要应用将不可信 JSON 作为 `minimatch.defaults()` 或每次调用选项，本项目不满足该前提。
- **处置建议**：升级 `minimatch` 到 `>= 11.0.11`（建议 `11.0.25`）。
- **参考链接**：[GitHub Advisory](https://github.com/isaacs/minimatch/security/advisories/GHSA-2mvf-44v5-7m6v)、[NVD](https://nvd.nist.gov/vuln/detail/CVE-2026-162249)、[修复提交](https://github.com/isaacs/minimatch/commit/f65b8ebfc7ab22bebe353d289de85c8705f558bc)

### 告警 #7（低危）`minimatch` — `optionsKey()` 缓存键碰撞导致缓存投毒

- **GitHub 告警**：https://github.com/sander-i/steadtrack/security/dependabot/7
- **漏洞编号**：CVE-2026-162211 / GHSA-49wm-jrhm-7jr8 / CWE-1289
- **严重级别**：低危（Low），CVSS 3.1 评分 3.7，向量 `CVSS:3.1/AV:N/AC:H/PR:N/UI:N/S:U/C:N/I:L/A:N`
- **生态与清单**：npm，`frontend/package-lock.json`，`development`
- **当前版本**：`minimatch@11.0.10`
- **受影响范围**：`>= 11.0.3, <= 11.0.11`
- **修复版本**：`11.0.12`
- **漏洞说明**：`optionsKey()` 对非默认 `braceExpandMax` / `maxGlobstarRecursion` 使用 `JSON.stringify`，把 `NaN`、`Infinity`、`-Infinity` 与 `null` 序列化为同一个键，导致不同匹配行为的选项共享模块级缓存。攻击者通过含 `1e999` 等 JSON 传入 `Infinity`，可污染后续使用 `null` 或 `NaN` 的可信调用，改变匹配结果（例如使递归深度上限从 200 变为无上限）；无代码执行、无数据泄露、不修改 `Object.prototype`。
- **对 SteadTrack 的影响**：仅存在于 ESLint 相关开发工具链；利用需要应用从不可信 JSON 构造 minimatch 选项并使用 `null`/`NaN` 值，本项目不满足该前提。
- **处置建议**：升级 `minimatch` 到 `>= 11.0.12`（建议 `11.0.25`）。
- **参考链接**：[GitHub Advisory](https://github.com/isaacs/minimatch/security/advisories/GHSA-49wm-jrhm-7jr8)、[NVD](https://nvd.nist.gov/vuln/detail/CVE-2026-162211)、[修复发布 v11.0.12](https://github.com/isaacs/minimatch/releases/tag/v11.0.12)

## 4. 修复路线建议

| 优先级 | 对象 | 目标 | 处理方式 |
|---|---|---|---|
| P1 | `jjwt-impl@0.12.6`（运行时） | 跟踪上游修复版本；当前先加前置防护 | `JwtTokenProvider.parse()` 前增加 JWS 段数与长度校验，拒绝 5 段 JWE 及超长 token；在 nginx / 网关限制请求头大小；上游发布修复后升级 `jjwt.version` 并跑认证相关测试 |
| P2 | 根级 `minimatch@11.0.10` | `11.0.25` | 通过 `npm update minimatch` 或 `overrides` 升级，覆盖告警 #5、#6、#7；ESLint 相关测试回归 |
| P2 | 嵌套 `minimatch@10.2.6`（`editorconfig`、`glob@13.0.7` 下） | `11.0.25` | 优先升级父级 `editorconfig` / `glob` / `js-beautify` / `@vue/test-utils`；若父级尚未放宽版本范围，使用定向 `overrides`，升级后执行 `npm ci`、`npm run lint`、`npm run typecheck`、Vitest、`npm run build` 验证 |
| P3 | `glob@13.0.7` | `14.0.6+` | 随 `js-beautify` / `@vue/test-utils` 升级或定向 `overrides` 提升，验证测试工具链兼容性 |
| P3 | `minimatch@5.1.9`（`@redocly/openapi-core` 下） | 暂不处理 | 不在当前任何告警受影响范围内，且为上游固定版本；不要盲目全局覆盖，以免破坏 `openapi-typescript` |

> 说明：本表为处置建议，本次仅整理告警文档，未修改依赖清单，也未执行升级或回归测试。npm 依赖升级后建议以 `npm audit` 与 GitHub Dependabot 告警关闭情况作为验收标准。

## 5. 复核命令

```powershell
# 查询当前未关闭的 Dependabot 告警（需已登录 gh）
gh api "repos/sander-i/steadtrack/dependabot/alerts?state=open&per_page=100"

# 查看前端实际依赖版本与路径
cd frontend
npm ls minimatch glob --all

# 查看后端 JJWT 依赖树
cd backend
mvn dependency:tree "-Dincludes=io.jsonwebtoken"
```

## 6. 数据说明

- 告警编号、严重级别、CVSS、受影响范围、修复版本、依赖清单路径均取自 2027-01-01 的 GitHub Dependabot open alerts API 返回结果。
- 当前安装版本来自本地 `frontend/package-lock.json`、`frontend/package.json` 与 `backend/pom.xml`；Dependabot 的 `first_patched_version` 只代表该告警的最低修复版本，其中 `minimatch` 的多条告警应统一升级到当前满足全部告警的版本 `11.0.25`。
- 仓库默认分支上显示的 7 个漏洞与当前 `feat/iteration-release-upgrade` 分支的依赖声明一致；若后续依赖清单变更，本快照需重新核对。
