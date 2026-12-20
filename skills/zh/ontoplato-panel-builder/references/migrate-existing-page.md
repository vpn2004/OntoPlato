# 把已经写好的页面搬进产品层

把现成页面（旧业务页、前端原型或独立 Vue 页）迁入 OntoPlato 产品层时按本步骤推进。目标：**搬完后人能看、能做的不丢，智能体也能经同一份表单、按钮、接口与权限操作这张页面。**

## 1. 先翻清单，不照搬源码

原页面是**做成什么样的依据**，不是拿来粘贴的源代码。动手前先列出两张验收清单（只搬现在真在用的）：

1. **可见业务内容清单**：列表列、汇总数字、详情字段/卡片、图表及不同角色可见范围。
2. **可执行操作清单**：筛选、切页签、跳详情、新建、编辑保存、删除、审批、批量操作及确认要求。

## 2. 哪些直接搬，哪些按规范重写

排布结构（用标准 HTML、Flex/Grid、`@container` 和平台设计变量）与不显示本体数据的静态文案（多语言放 `panel.json` `content.messages`）可直接搬。直接请求业务接口、前端计算/判断、手画数据视图和第三方 UI（`el-*`、`--el-*`、`v-loading`、`element-plus`）一律按[规范](standard.md) 3.1 重写。

## 3. 映射到本体与产品层

用 `node <this-skill>/scripts/ontomato.mjs panel type <类型ID>` 核对已有读法与操作：

| 原页面上的东西 | 落到哪里 |
| --- | --- |
| 客户业务类列表/详情/表单 | 通用读法 `query`/`record`/`form`/`createForm` 绑官方基础组件 |
| 平台对象（`platform:*`） | 平台内置读法与管理操作 |
| 带口径的统计、汇总句、状态判断 | 能力层建 `MetricView` 或 `Action`，组件仅做规范 3.1 第 4 条允许的格式化 |
| 编辑、删除、审批、新建、全局操作 | 绑定已发布 `Action`（新建与全局用无目标 `Action`，写法与边界见[客户对象表单与动作](panel-authoring/recipes/customer-object-forms-and-actions.md)） |
| 缺失的业务能力 | 由能力层拥有者补齐，不在面板脚本里兜底 |

## 4. 状态、组件与按钮

- **状态与地址**：遵循[公开状态与 `deepLink` 规则](panel-authoring/recipes/url-parameters.md#公开状态与-deeplink-规则权威规则)；投影只读输出用 `usePanelOutput(member, name)` 读取，不建成可写公开状态。
- **选组件与调外观**：遵循[组件与资产复用顺序](panel-authoring/recipes/component-vs-panel-responsibility.md#组件与资产复用顺序权威规则)及[控件与护栏](panel-authoring/recipes/controls-and-guardrails.md#用面板-css-覆盖官方组件外观)。
- **按钮分工**：按[规范](standard.md) 3.1 第 2 条与[布局与页头](panel-authoring/recipes/layout-and-page-header.md)区分本地 `<sdk-button>`、业务操作投影和表单保存/放弃（跨成员提交草稿用 `operationDrafts`）。

## 5. 入口、准入与外框

- **应用入口**：按 `ontoplato-app-builder` 的 `GUIDE.md` 声明 `app-` ID、`/applications/<app-id>/` 路径、不进菜单的详情页（`inMenu: false`，仍须列入 `initialOpenEntryIds`）；跨入口跳转地址由入口经 `panelUses[].inputs` 传入 `external: true` 状态（见[URL 参数配方](panel-authoring/recipes/url-parameters.md)）。
- **外框面板**：默认省略使用平台通用外框；仅多入口共享外框级状态时自写外框（`frame.<name>`），对话旁不画外框。

## 6. 怎么确认搬对了

1. `panel check <应用源目录>` 零报错。
2. 按 `ontoplato-app-builder` 的 `GUIDE.md` 预览并发布，打开已发布入口。
3. 拿第 1 步两张清单在真实数据下逐条核验，确认无权时被拥有者拒绝或隐藏。
4. 同时在整页宽度与对话旁窄宽度下检查无溢出、折叠自然、弹层可滚。
5. 对话旁实测助手：`observe_display`、`present` 切记录/页签/新建弹窗、`fill_form`、`page_action` 保存或删除，与人工操作一致。

## 7. 常见错法补充（规范 3.1 正反例之外）

| 常见错法 | 正确做法 |
| --- | --- |
| 把整行记录传进单元格插槽自己画或算数 | `ObjectList` 插槽只收当前列 `value`/`displayText`/`tone`；行详情用嵌套投影 `:inputs="{ target: ref }"`（见[列表插槽与行操作](panel-authoring/recipes/list-slots-and-row-operations.md)） |
| 未绑可写公开 `selected` 状态却指望整行可点选 | 列表投影声明 `outputs.selected` 接到可写公开状态，或用 `@choose` 跳详情入口 |

## 8. 示例：学员名册与维护

旧页（直调接口、前端数待审人数、手画 `el-table` 按 `pendingDays > 3` 标红、弹窗/筛选留在私有状态）以[左列表与详情编辑模板](templates/list-detail-edit/README.md)起手：选中学员、搜索词和编辑态声明为公开状态（仅选中与搜索进地址）；列表、详情、新建、保存绑学员类的通用读法与具名动作；待审数用指标投影；删除用 `OperationButton`；写后由平台自动重读受影响列表与指标。
