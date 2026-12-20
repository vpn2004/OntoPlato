# 扁平命名 URL 参数与 `deepLink` 规则

## 公开状态与 `deepLink` 规则（权威规则）

- **哪些状态进 `manifest.state`**：决定用户看到哪部分业务内容或打开业务表单/弹窗的状态（选中对象、页签、视图模式、搜索词、筛选、排序、编辑模式、新建/授权弹窗开关等），一律声明为面板公开状态，以便人和智能体通过 `present` 共用同一套视图控制；不影响业务内容的浏览位置与纯本地瞬态交互（列表页码与每页条数、滚动位置、悬停、帮助提示展开）留在组件或 Vue 私有状态里，不要求声明成公开状态，也不写入地址。
- **哪些状态允许标 `deepLink: true`**：**只有回到同一视图所需的状态**才能标 `deepLink: true`——例如 `selected`、`tab`、`search`、`filter`、`sort`、视图模式。
- **严禁标 `deepLink: true` 的状态**：`creating`、`grantDialog`、`dialog`、`compose`、`editingEntryId` 等弹窗开关与瞬时编辑态**严禁标 `deepLink: true`**（保持 `deepLink: false`），避免把链接发给他人时一打开就自动弹框，同时仍保持公开以便智能体打开与检查。

## 用 `panelAddress` 构造扁平地址

面板里不写死目标入口地址：在面板 `manifest.state` 声明 `external: true` 的标量字符串状态（例如 `detailPath`、`mapPath`，`"default": ""`），由 `application.json` 对应入口的 `panelUses[].inputs` 传入目标路径（见 `ontoplato-app-builder` 的 `GUIDE.md`）；`panel uses <app-id>` 只返回调用者能进入的入口，不能用来核对声明。通过 `@ontomato/sdk/panel` 的 `panelAddress(path, state)` 生成跳转地址：

```js
import { panelAddress, usePanelContext } from "@ontomato/sdk/panel";

const { instance, navigate } = usePanelContext();
// 单类型对象状态 -> "<detailPath>?selected=belongs_to"
await navigate(panelAddress(instance.state.values.value.detailPath, { selected: ref.primaryKey }));
// 多类型 object-union 状态 -> "<mapPath>?selected=platform:ObjectType~Student&tab=relations"
await navigate(panelAddress(instance.state.values.value.mapPath, {
  selected: { className: "platform:ObjectType", primaryKey: "Student" },
  tab: "relations",
}));
```

每个 `deepLink: true` 字段各占一个扁平查询参数；各状态类型的编码见[地址中的状态](../RUNTIME.md#state-in-an-address)。外壳保留参数（`standalone`、`from`）以及 `frame.*` 参数会由 `panelAddress` 自动保留，不要把它们用作面板状态名。
