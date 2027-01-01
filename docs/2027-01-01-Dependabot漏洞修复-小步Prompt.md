# Dependabot 漏洞修复小步 Prompt（2027-01-01）

依据 docs/2027-01-01-Dependabot漏洞告警文档.md
顺序 J-01 → J-02 → J-03 → CI-01 → N-01 → N-02 → N-03
每条单独开一个会话，也可在同一会话按顺序逐条发，等上一条完成再发下一条
部署侧事项见文末

### J-01 拒绝非 3 段令牌

按告警文档 §3 告警 #1 与 §4 P1，JwtTokenProvider.parse() 在进入 JJWT 解析器前先按 . 校验段数，段数不等于 3 的 token 直接抛 JwtException
5 段 JWE 与其它非 3 段结构都走这条拒绝路径，不进入 Jwts.parser()
合法 3 段 token 的 HS256 校验与声明校验流程不变，补测试

### J-02 限制令牌长度

按告警文档 §3 告警 #1 与 §4 P1，JwtTokenProvider.parse() 在进入 JJWT 前拒绝长度超过 MAX_TOKEN_LENGTH 的 token 并抛 JwtException
MAX_TOKEN_LENGTH 取 4096，异常信息带上限值
3 段且不超 4096 字符的令牌行为不变，补测试

### J-03 异常令牌 401 断言

按告警文档 §3 告警 #1，JwtAuthenticationFilterTest 补 5 段 JWE 形态令牌与超过 4096 字符令牌用例
断言响应状态为 ACCESS_TOKEN_INVALID 对应的 401，过滤器链不继续，MDC 不写入 userId
补更新测试

### CI-01 固定日期格式化用例的时间

按 PR #3 Frontend CI 失败，只改 itemFormat.spec.ts 的日期断言所在用例，用 vi.useFakeTimers() 和 vi.setSystemTime(NOW) 固定时间，结束后用 vi.useRealTimers() 恢复
保留 formatEventValue('due_date', '2026-12-05') 返回 12月5日 的原断言和跨年格式化语义
更新该用例，跑这个 spec 和前端全量测试

### N-01 根级 minimatch 升到 11.0.25

按告警文档 §3 告警 #5、#6、#7 与 §4 P2，eslint 依赖链解析到的根级 minimatch 从 11.0.10 升到 11.0.25
范围内能满足时直接靠 lockfile 刷新，不额外加全局覆盖，@redocly/openapi-core 下的 minimatch@5.1.9 保持原样
不新增测试，既有前端测试与构建保持通过

### N-02 嵌套 minimatch 升到 11.0.25

按告警文档 §3 告警 #2、#4 与 §4 P2，editorconfig 与 glob 依赖链下的 minimatch@10.2.6 解析到 11.0.25
父级还没放宽版本范围时，在 frontend/package.json 用指向父包的定向 overrides，不搞全局覆盖
lockfile 中不再出现 minimatch@10.2.6，minimatch@5.1.9 保持原样，既有前端测试与构建保持通过

### N-03 glob 升到 14.0.6

按告警文档 §3 告警 #3 与 §4 P3，js-beautify 依赖链下的 glob 从 13.0.7 升到 14.0.6
优先升级父级 js-beautify 或 @vue/test-utils，父级不跟上时对 js-beautify 定向 overrides
glob 升级后 N-02 的 minimatch 解析结果保持 11.0.25，既有前端测试与构建保持通过

## 需单独处理的事项

nginx 头大小限制 在 deploy/nginx/conf.d/steadtrack.conf 的 /api/ location 显式设置 client_header_buffer_size 与 large_client_header_buffers，上限对齐 J-02 的 4096 字符，属部署配置，改完要 reload nginx，人工确认后执行

jjwt 上游修复版本 告警 #1 当前没有修复版本，等上游发布后升级 backend/pom.xml 的 jjwt.version，再回归后端认证相关测试

告警关闭复核 推送后在 GitHub 看 7 个 Dependabot 告警自动关闭情况，配合 npm audit 复核

minimatch@5.1.9 在 @redocly/openapi-core 下，不在任何当前告警范围，暂不处理
