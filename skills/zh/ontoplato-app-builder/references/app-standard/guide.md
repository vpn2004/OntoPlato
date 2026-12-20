# 照 OntoPlato 标准拆应用

把已有应用按 OntoPlato 标准拆成清单，再由 `ontoplato-panel-builder` 编写和检查面板与投影，按 [应用构建技术指南](../../GUIDE.md) 组装、预览并发布。

## 先读

先读 [SKILL.md 四层归属与权限三问](../../SKILL.md#应用怎样构成怎么拆到各层)，以及 `ontoplato-panel-builder` 中的产品层规范（`references/standard.md`）。要把现成页面直接搬进产品层时，配合阅读 `ontoplato-panel-builder` 的 `references/migrate-existing-page.md`。

## 步骤

### 1. 列出要改造的页面和入口

每张页面记四样：地址、菜单名、谁能进、页面上能做哪些事。先列全，不拆。

### 2. 逐张页面拆

照 [references/decomposition.md](references/decomposition.md) 的模板，一张页面出一份清单，把页面上每一块归到下面六处之一：

| 页面上的东西 | 归到哪 |
| --- | --- |
| 怎么画、怎么交互（列表、表单、图、按钮、树） | 基础组件 |
| 基础组件绑定本体数据、操作或智能体 | 投影 |
| 这一块内容怎么排、选中了什么、各部分怎么联动 | 面板 |
| 地址、菜单名、谁能进 | 应用的入口 |
| 怎么算、怎么改、按什么步骤办 | 能力层（指标、函数、动作、流程） |
| 谁能做哪个操作、谁能看哪些数据 | 治理（操作授权、行列权限，经角色给人） |

拆解要点（条文见 `ontoplato-panel-builder` 的 `references/standard.md` 2.1、3.1）：

- **看是否接了本体数据或操作，不看以后会不会复用**；接了就是投影，避免遗漏在私有代码里导致智能体看不见。
- **界面里不留业务规则与权限判断**：计算、校验、状态流转归能力层；谁能做、谁能看归治理。
- **别处也要用的整块内容做成面板复用**；只拆当前真在用的，不为将来提前补全。

### 3. 对齐平台已有能力

- 盘点本体里已有的类、关系、指标、动作，缺的列为前置建项。
- 通用读法、指标视图、动作与平台对象的绑定规则见 `ontoplato-panel-builder` 的 `references/standard.md` 2.1.3 与 `references/management-pages.md`；组件与外观复用按 `ontoplato-panel-builder` 的 `references/panel-authoring/recipes/component-vs-panel-responsibility.md`；多入口共享上下文用 `ontoplato-panel-builder` 的 `references/templates/app-frame/README.md`。

### 4. 定应用入口表

按 [GUIDE.md 应用源码结构](../../GUIDE.md#应用源码结构) 与 [SKILL.md 权限三问](../../SKILL.md#应用怎样构成怎么拆到各层) 列出每个入口的地址、面板、传入值、菜单名/分组、是否进菜单以及谁能进（包括不进菜单的详情页）。

### 5. 自查与产出

对照 `ontoplato-panel-builder` 的 `references/standard.md` 3.1 自查：原页面能做的事清单里是否全有对应投影和操作、业务规则与权限判断有没有留在面板/组件里、有没有组件直调接口、是否把当前选中写死、每个用户要进的入口（含详情页）是否都定了谁能进。

产出三件：每张页面一份拆解清单、前置建项汇总（本体/能力/治理/自定义组件）、应用入口表。例子见 [references/example.md](references/example.md)。

## 常见的拆错

| 拆错 | 应该 |
| --- | --- |
| 把一整张页面当成一个“大组件” | 页面是面板；面板里是接了数据的投影 |
| 组件里写死显示“订单” | 组件只管怎么画；显示订单是投影的事 |
| 按钮点了在界面里改几个字段再保存 | 做成能力层的一个动作，按钮只发起它 |
| 把“当前学期”这类全应用共用的选择存在某张页面里 | 放在应用外框面板的状态里，由入口传给各张面板 |
| 只给进菜单的入口定了谁能进，详情页没定 | 每个用户要进的入口都定谁能进，与是否进菜单无关 |
