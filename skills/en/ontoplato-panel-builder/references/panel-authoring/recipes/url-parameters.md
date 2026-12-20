# Flat Named URL Parameters and `deepLink` Rules

## Public state and `deepLink` rules (authoritative rule)

- **What belongs in `manifest.state`**: any state that decides which business view, form, or dialog is shown (`selected`, `tab`, view mode, `search`, `filter`, `sort`, edit mode, create/grant dialog toggles) must be declared as public panel state so humans and agents share the same view controls via `present`. Browsing position and purely local ephemeral UI interactions that do not change business content (list page number and page size, scroll position, hover, tooltip expansion) stay inside the component or private Vue state — neither declared as public state nor written to the address.
- **What may set `deepLink: true`**: mark **only** state needed to restore the exact same view (`selected`, `tab`, `search`, `filter`, `sort`, view mode) with `deepLink: true`.
- **What must never set `deepLink: true`**: dialog toggles and active-edit trackers (`creating`, `grantDialog`, `dialog`, `compose`, `editingEntryId`) must **never** set `deepLink: true` (keep `deepLink: false`) so shared links never pop open transient dialogs while staying public for agent inspection and control.

## Build flat URLs with `panelAddress`

Never hardcode destination entry paths inside a panel: declare `external: true` scalar string states in `manifest.state` (such as `detailPath` or `mapPath`, `"default": ""`) and wire the target paths from `panelUses[].inputs` in `application.json` (see `ontoplato-app-builder`'s `GUIDE.md`); `panel uses <app-id>` lists only the entries the caller can open and cannot confirm declarations. Construct addresses using `panelAddress(path, state)` from `@ontomato/sdk/panel`:

```js
import { panelAddress, usePanelContext } from "@ontomato/sdk/panel";

const { instance, navigate } = usePanelContext();
// Fixed single-type object state -> "<detailPath>?selected=belongs_to"
await navigate(panelAddress(instance.state.values.value.detailPath, { selected: ref.primaryKey }));
// Multi-type object-union state -> "<mapPath>?selected=platform:ObjectType~Student&tab=relations"
await navigate(panelAddress(instance.state.values.value.mapPath, {
  selected: { className: "platform:ObjectType", primaryKey: "Student" },
  tab: "relations",
}));
```

Each `deepLink: true` field becomes its own flat query parameter; the encoding for each state type is in [State in an address](../RUNTIME.md#state-in-an-address). `panelAddress` preserves the shell-reserved query parameters (`standalone`, `from`) and `frame.*` parameters; never use them as panel state names.
