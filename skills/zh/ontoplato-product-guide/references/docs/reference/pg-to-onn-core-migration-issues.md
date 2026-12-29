# PostgreSQL 迁移至 ONN-Core（内嵌 SQLite）问题台账与上游同步检查清单

> **文档用途**：汇总 OntoPlato 从 PostgreSQL 迁移至 ONN-Core（双引擎：图/向量 + 内嵌 SQLite 多库托管 + 命名锁）过程中遇到的全部兼容性问题、根因、修复方案与自动化防回归守卫。  
> **维护约定**：后续每次遇到新的 PG → ONN-Core 适配问题时，直接追加到对应章节或文末「后续追加记录」；每次合并 OntoPlato 上游版本时，按文末「上游版本同步检查清单」逐项核验。

---

## 一、SQL 方言与语法差异（PostgreSQL vs SQLite）

| 编号 | 问题类型 | 典型报错 / 现象 | 根因分析 | 修复方案 | 关键文件 / Commit | 自动化守卫 |
| --- | --- | --- | --- | --- | --- | --- |
| SQL-01 | **数据修改 CTE**（`WITH x AS (DELETE/UPDATE/INSERT ...)`） | 定时任务升级、已执行查询记录清理报 SQLite 语法错误 | SQLite 不支持在 CTE 内部执行 `DELETE` / `UPDATE` / `INSERT` | 对 `OnnCoreSqliteDataSource` 拆分为显式顺序语句（先 `SELECT` ID，再 `DELETE`/`UPDATE`） | `ExecutedQueryTracker.java`、`TriggerUpgradeReferences.java`（`79c38bab`） | ✅ `sqlite-compat-guard.test.ts` |
| SQL-02 | **`FROM unnest(...) JOIN` 与 `SELECT unnest(...)`** | 新建应用 / 工作区状态查询、Praxis 台账报 `no such function: unnest` | `sql-dialect.ts` 仅能改写 `= ANY($N)`，无法自动改写表值函数 `FROM unnest(...) JOIN` 和 `SELECT unnest(...)` | 改为动态 `IN ($1, $2, ...)` 或应用层拆分循环查询 | `packages/agent-runtime/src/workspaces.ts`（`6f8d3196`）、`apps/praxis/src/ledger.ts`（`4484e615`） | ✅ `sqlite-compat-guard.test.ts` |
| SQL-03 | **`LATERAL JOIN` / `jsonb_array_elements` / `jsonb_agg` / `string_agg`** | 域创建、动作/函数/规则/工作流查询、Episteme 读取、面板依赖读取报错 | SQLite 无 `LATERAL` 子查询、无 `jsonb_array_elements`/`jsonb_agg`，且字符串聚合为 `group_concat` | 改为标准 `JOIN` + `json_each(...)` 或应用层聚合；Java/TS 各自加 ONN-Core 分支 | `ActionDao.java`、`FunctionDao.java`、`JSONRuleDao.java`、`WorkflowDao.java`、`EpistemeReadService.java`、`TaskStore.java`、`entry-dependency-store.ts`（`3544088d`、`e2fc1403`） | ✅ `sqlite-compat-guard.test.ts` |
| SQL-04 | **`row_to_json(...)`** | 域初始化与部分实体查询报 `no such function: row_to_json` | PostgreSQL 专有整行转 JSON 函数 | 在 `OnnCoreSqliteDataSource.queryRows` 中识别外层 `SELECT row_to_json(t) FROM (...) t`，改写为内部查询并在 Java 侧水合 JSON 字段后序列化 | `OnnCoreSqliteDataSource.java`（`3544088d`） | ✅ `OnnSqlDialectTest.java` |
| SQL-05 | **JSONB 操作符与函数（`@>`、`jsonb_set`、`to_jsonb`、嵌套 `jsonb_set`、`jsonb_each`）** | 5.0 首页读取、面板操作意图审批、服务与模型配置保存失败 | SQLite 使用 `json_set` / `json_each` / `json_extract`，不支持 `@>`、`to_jsonb`、`::jsonb`、`||` 合并及 PG 布尔比较 | 在 `OnnSqlDialect.java` / `sql-dialect.ts` 中翻译常用 JSONB 函数；复杂场景（`@>`、多层 `jsonb_set`、JSON 合并）改为应用层读-改-写 | `OnnSqlDialect.java`、`sql-dialect.ts`、`operation-store.ts`、`BusinessConfigDao.java`、`platform-home/store.ts`（`91ee8f9b`、`716c0fd9`、`ddf86cf4`） | ✅ `sqlite-compat-guard.test.ts` + `sql-dialect.test.ts` |
| SQL-06 | **`AT TIME ZONE`、`ROW(...)`、`LEAST(...)`、`set_config(...)`** | 5.0 首页与 E2E 查询报语法错误或函数不存在 | PostgreSQL 专有函数/表达式；SQLite 使用 `MIN(...)` 替代 `LEAST(...)`，无 `set_config` / `AT TIME ZONE` | 在 `OnnSqlDialect.java` 和 `sql-dialect.ts` 中统一剥离或等价改写（`LEAST -> MIN`、`set_config -> noop` 等） | `OnnSqlDialect.java`、`sql-dialect.ts`（`91ee8f9b`、`9a01e432`、`e2fc1403`） | ✅ `sql-dialect.test.ts` + `OnnSqlDialectTest.java` |
| SQL-07 | **JSON 路径 `= ANY($N)` 与空数组展开** | `col->>'k' = ANY($1)` 或传入空数组时查询失败 | 左侧含 JSON 路径表达式时旧正则无法匹配；空数组 `IN ()` 报语法错误 | 扩展 `ANY($N)` 正则支持 JSON 路径表达式；空数组统一改写为 `1 = 0` | `OnnSqlDialect.java`、`sql-dialect.ts`（`9a01e432`、`e2fc1403`） | ✅ `OnnSqlDialectTest.java` + `sql-dialect.test.ts` |
| SQL-08 | **PostgreSQL 全文检索（`to_tsvector` / `plainto_tsquery` / `@@`）** | Episteme 与日志/规则检索报错 | SQLite 不支持 PG `tsvector`/`tsquery` 语法 | 在 ONN-Core 分支退化为 `LIKE` / `LOWER(...)` 匹配或调用 ONN-Core 语义向量检索 | `EpistemeReadService.java`、`ServiceLogStore.java`（`e2fc1403`） | 人工核验 |
| SQL-09 | **写入语句缺少 `NOT NULL` 列 / 重复列迁移** | `closeAdmission` 插入失败；重复执行 `ALTER TABLE ADD COLUMN` 失败 | PG 隐式默认或 `ADD COLUMN IF NOT EXISTS` 与 SQLite 行为不一致 | 补齐 `closeAdmission` 显式列；在 `OnnCoreSqliteDataSource.execIgnoringDuplicateColumn` 中安全忽略 `duplicate column name` | `packages/agent-runtime/src/store.ts`（`6f8d3196`）、`OnnCoreSqliteDataSource.java` | ✅ 单测覆盖 |

---

## 二、JDBC / Node.js 驱动与类型映射差异

| 编号 | 问题类型 | 典型报错 / 现象 | 根因分析 | 修复方案 | 关键文件 / Commit | 自动化守卫 |
| --- | --- | --- | --- | --- | --- | --- |
| DRV-01 | **JDBC 批处理缺失（`addBatch` / `executeBatch`）** | 开物发布应用时 Java 报 `IllegalStateException: No result array`（`GovernedProductStore.insertReferences:262`） | `OnnCoreSqliteDataSource` 的 `Statement`/`PreparedStatement` 动态代理未实现批处理方法，`executeBatch()` 落入默认分支返回 `null`，触发 Spring `JdbcTemplate.batchUpdate` 断言失败 | 为 `Statement` 和 `PreparedStatement` 代理完整实现 `addBatch()`、`clearBatch()`、`executeBatch()`、`executeLargeBatch()` | `OnnCoreSqliteDataSource.java`、`OnnCoreSqliteDataSourceTest.java`（`8af5ad6e`） | ✅ `OnnCoreSqliteDataSourceTest.java` |
| DRV-02 | **Java `ResultSet`/`Map` 不安全强转** | 向量重建、触发器升级、域配置导入导出报 `ClassCastException: Long cannot be cast to Integer`（或 `Boolean`/`Timestamp`/`UUID`/`PGobject`） | ONN-Core SQLite gRPC 驱动将整数解码为 `Long`、布尔解码为 `0/1`、时间解码为 ISO-8601 字符串，而非 PG JDBC 的 `Integer`/`Boolean`/`Timestamp`/`PGobject` | 统一使用 `rs.getObject(col, Integer.class)`（由 `OnnCoreSqliteDataSource.coerceTypedObject` 安全转换）或 `Number`/`Instant` 安全工具函数 | `VectorRebuildStateDao.java`（`9d697575`）、`TriggerUpgrade.java`、`DomainConfigPackage.java`（`ddf86cf4`） | ✅ `sqlite-compat-guard.test.ts` |
| DRV-03 | **SQLite 布尔值 `0/1` 与 ISO-8601 时间戳比较** | 智能体鉴权失效、超时截止时间判断异常 | PG 返回 `true/false` 及 `TIMESTAMPTZ`，SQLite 存储为 `0/1` 及文本时间戳 | 显式兼容 `0/1` 布尔判断（`OntologyAgentAccess.java`）与统一 ISO-8601 时间格式（`AgentCaller.java`） | `AgentCaller.java`、`OntologyAgentAccess.java`（`9a01e432`） | 人工核验 |
| DRV-04 | **Node.js `TIMESTAMPTZ` 字段水合为 `Date`** | 5.0 首页读取与部分 TS Store 调用 `.toISOString()` 报 `is not a function` | `pg` 驱动自动将 `TIMESTAMPTZ` 列转为 JS `Date`，ONN-Core SQLite 返回字符串 | 在 `OnnPgPool` 查询结果后处理中按时间戳模式/列名自动水合为 `Date` | `packages/onn-core-adapter/src/onn-pg-pool.ts`（`91ee8f9b`） | ✅ 适配器单测 |

---

## 三、ONN-Core 本体/向量检索与取数员（Retriever）适配

| 编号 | 问题类型 | 典型报错 / 现象 | 根因分析 | 修复方案 | 关键文件 / Commit | 自动化守卫 |
| --- | --- | --- | --- | --- | --- | --- |
| ONN-01 | **取数员不了解 ONN-Core DSL 能力边界，反复试错** | 交叉统计类问题耗时 6 分钟+、调用 75 次、32 次报错 | 1) `modelContext()` 未向取数员注入 ONN-Core 数据源约束；2) `ErrorText.queryError()` 吞掉了适配器契约报错细节；3) `OnnCoreQueryPlan.RULES` 与 `DslGrammarValidator` 对多步聚合规则描述不一致 | 1) 在 `DataAdapter` 新增 `queryConstraints()`，将 `OnnCoreQueryPlan.RULES` 注入 `OntologyRetrievalService.modelContext()`；2) `ErrorText.queryError()` 透出契约报错；3) 对齐 `OnnCoreQueryPlan.RULES`、`DslGrammarValidator` 与 `skills/{zh,en}/ontoplato-query/SKILL.md`（优化后耗时降至 48s / 17 次调用 / 1 次报错） | `DataAdapter.java`、`OnnCoreQueryPlan.java`、`OntologyQueryService.java`、`OntologyRetrievalService.java`、`ErrorText.java`、`skills/{zh,en}/ontoplato-query/SKILL.md`（`4f623148`、`79c38bab`） | ✅ `ErrorTextTest.java` + `pnpm check:skills` |
| ONN-02 | **Python 取数超时配置 NPE** | `BusinessConfig.getDslCookerTimeout()` 抛出 `NullPointerException` | 零 PG 环境下部分配置项为 `null` 时直接拆箱 | 增加空值保护与合理默认值 | `BusinessConfig.java`（`4f623148`） | 单测 / 编译检查 |
| ONN-03 | **对象浏览器实例图谱/边属性开关** | 实例关系图谱分页或边属性缺失 | ONN-Core 服务端默认未开启快照分页与边属性特性开关 | 部署 ONN-Core 时启用 `OMS_SNAPSHOT_PAGINATION_ENABLED=true` 与 `OMS_EDGE_ATTRIBUTES_ENABLED=true` | 部署环境配置（`runtime.env` / systemd） | 部署检查项 |

---

## 四、前端、开物（App Builder）与运行环境集成问题

| 编号 | 问题类型 | 典型报错 / 现象 | 根因分析 | 修复方案 | 关键文件 / Commit | 自动化守卫 |
| --- | --- | --- | --- | --- | --- | --- |
| APP-01 | **开物预览报错：`Cannot destructure property 'data' of 'undefined'`** | 含 `<metric-view-data v-slot="{ data, loading, error }">` 的面板（如质量总览、检验与过程质量）在预览区直接崩溃 | `MetricViewData` 虽在 `catalogue-components.ts` 声明，但遗漏在 `base-components.ts` 中，`prepareTemplateComponents` 未将其注册到面板 Vue 实例，Vue 将其视为未知标签并传入 `undefined` | 将 `MetricViewData` 加入 `packages/apps-sdk/src/base-components.ts` | `packages/apps-sdk/src/base-components.ts`（`8af5ad6e`） | ✅ `@ontomato/apps-sdk` 单测（105/105） |
| APP-02 | **预览与已发布应用报错：`MetricViewData must be mounted in a page that provides the MetricView client`** | 注册 `MetricViewData` 后，在预览区和已发布应用中均报缺少 `MetricView` client | 每个面板和预览框均使用独立 `Vue.createApp()` 挂载，Vue 的 `provide/inject` 不会跨 `createApp` 继承主应用的 `metricViewsKey` | 在 `PanelRuntimeHostPorts` 新增 `installPanelApp`，由 `platform-web` 注入 `activeServiceManager.install(app)`，并在 `panel-host.ts` 与 `panel-preview-frame.ts` 挂载时调用 | `host-ports.ts`、`panel-host.ts`、`panel-preview-frame.ts`、`shell.ts`、`panel-runtime-setup.ts`（`8af5ad6e`） | ✅ `typecheck` + E2E 验收 |
| APP-03 | **下游 RPC 异常被误报为表单字段校验错误** | 发布抽屉无端展示 `此项必填。` + 3 条 `请选择有效选项。` | `project-operation-calls.ts` 的 `formWrite` 将整个异步写入包裹在 `catch (z.ZodError)` 中，下游接口响应解析失败被误当成表单字段错误 | 拆分为 `parseFormInput`，仅对表单入参解析转换 `FormValidationRefusal` | `project-operation-calls.ts`（`8af5ad6e`） | ✅ `publish-form.test.ts` |
| ENV-01 | **`agent-runtime` 沙箱执行依赖缺失** | 取数员或应用构建器执行 Python/CLI 脚本失败 | 裸机直接运行缺少 `nsjail`、`socat`、`python3`、`ontomato-pi` 与 `seccomp.json` | 统一使用官方 `ontoplato-agent-runtime` 沙箱容器镜像挂载工作目录运行 | 容器编排配置 | 部署检查项 |

---

## 五、现有自动化防回归守卫一览

每次合并上游或改动数据库访问代码后，务必执行以下命令：

```bash
# 1. ONN-Core 适配器与 SQLite 静态防回归守卫（扫描 Java 强转、修改型 CTE、TS PG 专有语法）
pnpm --filter @ontomato/onn-core-adapter test

# 2. Java SQLite 方言与 JDBC 批处理单测
./mvnw -B -ntp -pl packages/data-engine-core -Dtest=OnnSqlDialectTest,OnnCoreSqliteDataSourceTest,ErrorTextTest test

# 3. 开物发布表单与 SDK 组件目录单测
pnpm --filter @ontomato/workbench-server test -- src/services/app-builder/__tests__/publish-form.test.ts
pnpm --filter @ontomato/apps-sdk test

# 4. 技能构建与双语一致性检查
pnpm build:skills && pnpm check:skills
```

---

## 六、上游版本同步检查清单（Upstream Sync Checklist）

每次拉取并合并 OntoPlato 上游分支（如 `upstream/release/5.0` 或 `upstream/develop`）后，按以下步骤逐项检查：

- [ ] **Step 1：运行全部静态守卫与核心单测**（执行第五节全部 4 组命令，确保 0 失败）。
- [ ] **Step 2：审查上游新增/修改的 SQL 语句**（重点检查 `git diff <old>..HEAD -- '**/*.java' '**/*.ts'`）：
  - [ ] 是否新增了 `WITH ... AS (DELETE|UPDATE|INSERT)` 修改型 CTE？
  - [ ] 是否新增了 `FROM unnest(...) JOIN`、`SELECT unnest(...)`、`LATERAL`、`jsonb_array_elements`、`jsonb_agg`、`string_agg`、`row_to_json`、`@>`、`jsonb_set`、`to_jsonb`、`to_tsvector`、`AT TIME ZONE`、`ROW(...)`、`LEAST(...)`？
  - [ ] 是否新增了 `jdbcTemplate.batchUpdate(...)` 或新的 JDBC `Statement`/`PreparedStatement` 方法调用（检查 `OnnCoreSqliteDataSource` 代理是否已覆盖）？
  - [ ] 是否新增了 `(Integer)/(Boolean)/(Timestamp)/(UUID)/(PGobject)` 对 `rs.getObject` / `Map.get` 的直接强转？
  - [ ] 是否新增了 `ALTER TABLE` / `CREATE TABLE` 迁移语句含 SQLite 不支持的 PG DDL 语法或约束？
- [ ] **Step 3：审查上游新增的 `apps-sdk` / `panel-runtime` 组件与 Provider**：
  - [ ] 新增可在 `panel.html` 模板直接使用的 SDK 组件，是否已同步注册到 `packages/apps-sdk/src/base-components.ts`？
  - [ ] 新增依赖主应用 `provide(...)` 的组件，是否已在 `installActiveServiceManager` / `installPanelApp` 中注入到独立面板 Vue 实例？
- [ ] **Step 4：审查取数员（Retriever）与技能变更**：
  - [ ] `OntologyRetrievalService.modelContext()` 是否仍保留 `dataSourceConstraints` 注入？
  - [ ] `skills/{zh,en}/ontoplato-query/SKILL.md` 中的 ONN-Core 查询约定是否被上游覆盖？
- [ ] **Step 5：构建部署并执行关键路径 E2E 冒烟**：
  - [ ] 登录（普通域管理员 + SuperAdmin）与 5.0 首页卡片加载无报错；
  - [ ] 模型与服务配置修改、保存、连通性测试（对话模型 + 向量模型）；
  - [ ] 对象浏览器实例图谱加载与取数员多维度交叉分析问答；
  - [ ] 开物（App Builder）新建应用、预览含 `<metric-view-data>` 的面板、发布应用并访问已发布应用页面。

---

## 七、后续追加记录

### [2026-12-20] 合并上游 `v5.0.0-rc.32`（`976fe1f3d`）新增 SQLite 适配记录（归类：SQL / APP / ENV）
- **现象**：
  1. `workbench` 启动报 `no such collation sequence: C (257)`（来自 `COLLATE "C"`）与 `near "exists": syntax error`（`to_regclass` 改写产生未加引号的 `AS exists`）。
  2. `data-engine` 启动迁移 `RetireDanglingCapabilityGrantsMigration` 报 `near "g": syntax error`（SQLite 不支持 `DELETE FROM tbl g` 表别名）。
  3. 开物 `#/app-builder` 列表报 503 `near "?": syntax error`（`project-store.ts` 使用了 PG JSONB `?` 运算符 `coauthor_ids ? $2`）。
  4. `rc.32` 新增了 `dist/builtin-panels/` 产物目录，若未运行 `build:sdk` + `node scripts/dev-panels.mjs .` 会导致全部内置面板 404。
  5. `rc.17+`（`7a98d20ea`）正式退役 `<metric-view-data>`，旧应用如仍使用该标签需迁移为 `<projection>` + `MetricCard`/`MetricChart`/`MetricTable`。
- **修复**：
  - `sql-dialect.ts` & `OnnSqlDialect.java`：新增 `COLLATE "C"/"POSIX" -> COLLATE BINARY`、`starts_with(a,b)` 翻译与 `to_regclass` 别名加双引号 `AS "${alias}"`。
  - Java 侧适配 `ApplicationCatalog`、`ApplicationCatalogUpgrade`、`VectorResourceDao`、`EpistemeDocumentLifecycle`、`GovernedProductStore`、`MarketInstallationStore`、`DomainDefaultPolicies`、`RetireDanglingCapabilityGrantsMigration`、`MemberPermissionPolicyDirectory`。
  - TS 侧适配 `project-store.ts`（`coauthor_ids @>` / `coauthor_ids ? $2`）、`owner-app-migration.ts`（`USING unnest(...)`）、`agent-runtime/src/store.ts`（`egress_*` 3 张新表）。
  - 扩展 `sqlite-compat-guard.test.ts` 覆盖 `USING unnest(...)`。
- **防回归守卫**：`pnpm --filter @ontomato/onn-core-adapter test`（12/12）+ `OnnSqlDialectTest`/`OnnCoreSqliteDataSourceTest`/`ErrorTextTest`（14/14）+ `publish-form.test.ts`（12/12）+ `pnpm check:skills`（26 skills / 102 pairs）。

### [2026-12-25] 合并上游 `v5.0.0-rc.46`（`2720a1eb6`）新增适配记录（归类：SQL / DRV / ONN / APP / ENV）
- **现象**：
  1. `JSONRuleDao` 启动 DDL 新增 `ALTER TABLE json_rule ADD COLUMN IF NOT EXISTS updated_at TIMESTAMPTZ NOT NULL DEFAULT now()` 与触发器语句；SQLite 的 `ALTER TABLE ADD COLUMN` 禁止带括号的表达式默认值 `DEFAULT (strftime(...))`。
  2. `KnowledgeDao.replacePlatformSemantics` 与 `VectorRebuildStateDao.deleteIfEmpty` 直接引用 PostgreSQL `pgvector` 列 `knowledge_vector` / `brief_vector`。
  3. `workbench-server` 后台轮询 `platformEventCursor` 报 `Invalid platform event page cursor`（SQLite 返回数字 `0`，而上游 `nextCursor` 为字符串 `"0"`，且 `SELECT value::text` 的 `::text` 转换此前被方言层直接剥离）。
  4. `EpistemeSchema.install` 对每个业务域执行 `CREATE SCHEMA "episteme_<24hex>"`、`md5(...)` 唯一索引及 `ontology.setPrettyJSONRule(ontology.getPrettyJSONRule(domain), domain)`；而 `AdminServiceImpl` 的 pretty 往返未保留 ONN-Core 属性级 `sourceName` 和关系级 `enable`，导致启动调谐后 ONN-Core 类映射校验报 `ONN schema mapping changed or field is disabled`；同时 `EpistemeRoutingAdapter` 查询知识空间表（`episteme_term` / `episteme_space`）时仍尝试建立 PostgreSQL JDBC 连接，导致 `取数员` 预检失败。
  5. `rc.46` 构建与容器运行环境变化：`apps/agent-runtime/build.node-test.mjs` 要求所有生产依赖具备 npm lockfile `integrity`（禁止外部 `file:` SDK 软链）；`@ontomato/apps-sdk` 构建依赖 `build-sdk-entry.mjs` 预生成 GeWu 组件；前端包构建入口为 `pnpm --filter @ontomato/workbench build:web`；`agent-runtime` 容器内置的 `/usr/local/lib/ontomato-{pi,codex,sandbox}` 升级为 Contract v2（移除 `engine.py` 旧 `file_bytes` 参数）；`data-engine` 需配置 `WORKBENCH_INTERNAL_URL` 指向 `workbench` 内部端口并挂载最新 `skills/` 目录。
- **修复**：
  - **SQL / JDBC 层**：`OnnSqlDialect.java` 将 `CREATE/DROP TRIGGER` 与 `CREATE/DROP SCHEMA` 设为 no-op，将 `ALTER TABLE` 中的 `DEFAULT now()` 改写为常量默认值 `'1970-01-01T00:00:00.000Z'`，将 `"episteme_<24hex>"."<table>"` 扁平化为 `"episteme_<24hex>__<table>"` 并解包 `md5(...)`；新增内存桥接驱动 `OnnCoreSqliteJdbcDriver`（`jdbc:onn-sqlite:<db>?currentSchema=<schema>`）与 `OnnSqlDialect.qualifyCurrentSchema`，使 `EpistemeRoutingAdapter` 无缝复用 `OnnCoreSqliteDataSource`；`sql-dialect.ts` 将 `::text` 翻译为 `CAST(... AS TEXT)` 并扩展裸 `SELECT to_regclass($1)` 改写；`platform-event-cursor.ts` 统一将游标转为字符串。
  - **ONN-Core 本体与向量层**：`KnowledgeDao` 与 `VectorRebuildStateDao` 在 ONN-Core 模式下改用 `vector_dims` 与 `vectorBackend.upsertVector`/`deleteVector`；`DomainConfigImportService.snapshotSqlite` 导出 `JSON_RULE` 时剔除 `revision`/`updated_at`；`AdminServiceImpl` 在 `getPrettyJSONRule`/`setPrettyJSONRule` 中完整保留 `sourceName` 与关系 `enable`。
  - **工程构建与守卫层**：将 `@onn-core/client` 的 TS gRPC 客户端与 `onn.proto` 内聚至 `packages/onn-core-adapter/`（仅依赖标准 `@grpc/grpc-js` 与 `@grpc/proto-loader`）；对齐 5.0 部署服务命名以通过 `legacy-deploy-names.node-test.mjs`；在 `sqlite-compat-guard.test.ts` 新增第 4 条静态守卫拦截未加 `isOnnCore()` 保护的 `knowledge_vector`/`brief_vector` 引用。
- **涉及文件**：`OnnSqlDialect.java`、`OnnCoreSqliteDataSource.java`、`OnnCoreSqliteJdbcDriver.java`、`EpistemeSchema.java`、`AdminServiceImpl.java`、`KnowledgeDao.java`、`VectorRebuildStateDao.java`、`DomainConfigImportService.java`、`packages/onn-core-adapter/*`、`platform-event-cursor.ts`、`deploy/docker-compose.{zero-pg,onn-core}.yml`。
- **防回归守卫**：`pnpm --filter @ontomato/onn-core-adapter test`（13/13）+ `OnnSqlDialectTest`/`OnnCoreSqliteDataSourceTest`/`ErrorTextTest`/`EpistemeRoutingAdapterTest`/`OntologyModelServiceImplTest`（104/104）+ `platform-event-consumer.test.ts` + `legacy-deploy-names.node-test.mjs` + `apps/agent-runtime/build.node-test.mjs` + `pnpm check:skills`（38 skills / 141 pairs）。

### [2026-12-29] 合并上游 `v5.0.0-rc.50`（`4260745c7`）并接入 `ONN-Core v17.1.1` 原生超越能力（归类：SQL / ONN / SDK）
- **现象与升级内容**：
  1. `v5.0.0-rc.50`（`#728`）在致知（Episteme）媒体 HTTP `Range` 按需流式预览中新增了 PostgreSQL 切片语法 `SELECT substring(bytes FROM ? FOR ?)` 与 `SELECT octet_length(bytes)`；SQLite 不支持 `FROM ? FOR ?` 语法。
  2. `ONN-Core v17.1.1`（`69df796`）已完成全量 16 项加固与只读 POST 路由隔离修复，原生支持图管道 `path_mode: "walk"`（同类自关联）、1 步服务端流式聚合（`streaming_dfs`，彻底破除 `4,999` 中间行上限与两步 `/temp01` 折中）、CoW 毫秒级动作沙箱（`SandboxService`）、流式 CAS 媒体服务（`BlobService` + `HTTP 206 Range`）及 8 个内置 SQLite PG 标量函数（含 `octet_length`）。
- **修复与增强**：
  - `OnnSqlDialect.java` 新增 `substring(expr FROM start FOR len) -> substr(expr, start, len)` 与 `substring(expr FROM start) -> substr(expr, start)` 翻译规则。
  - 将 `packages/onn-core-adapter` 内嵌 TS gRPC 客户端与 `proto/onn/v1/onn.proto` 同步升级至 `v17.1.1`（覆盖全部 8 个 gRPC 服务含 `SandboxService` / `BlobService`）。
  - 升级 `packages/data-adapters/onn-core`（`OnnCoreCapabilities`、`OnnCoreGraphCompiler`、`OnnCoreAdapter`、`OnnCoreHttpClient`、`OnnCoreQueryPlan`）：基于 `/api/v1/system/capabilities` 的 `v17_capabilities` 自动协商启用 `path_mode: "walk"` 与 1 步流式图聚合下推（直接调用 `POST /api/v1/query/pipeline`，同时向后兼容 `v16.0.1`），并补齐 CoW 动作沙箱 HTTP 原语。
- **防回归守卫**：`data-adapter-onn-core` 全量单测（164/164）+ `@ontomato/onn-core-adapter`（14/14，含 `v17.1.1` 8 服务 proto 加载守卫）+ `OnnSqlDialectTest`（含 `substring FROM..FOR` 用例）+ `pnpm check:skills`（38 skills / 141 pairs）。

> 后续遇到新问题时，按以下模板追加，并视情况补充到 `packages/onn-core-adapter/test/sqlite-compat-guard.test.ts` 或对应单测中：
>
> ```markdown
> ### [日期] 问题简述（归类：SQL / DRV / ONN / APP / ENV）
> - **现象**：
> - **根因**：
> - **修复**：
> - **涉及文件 / Commit**：
> - **防回归守卫**：
> ```
