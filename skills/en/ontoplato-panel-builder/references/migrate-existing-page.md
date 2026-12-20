# Migrating an Existing Page into the Product Layer

Follow these steps when moving an existing page (legacy business page, prototype, or standalone Vue page) into the OntoPlato product layer. Goal: **preserve everything humans can see and do while giving agents the exact same form, button, API, and permissions.**

## 1. Turn the original page into checklists, not copy-pasted code

The original page is your **specification**, not source code to copy. Before coding, list two checklists covering only what is actually used today:

1. **Visible business content**: table columns, summary numbers, detail fields/cards, charts, and role-based visibility.
2. **Executable actions**: filtering, tabs, detail navigation, create, edit/save, delete, approve, batch actions, and confirmation rules.

## 2. What moves over and what gets rewritten

Layout structure (standard HTML, flex/grid, `@container`, platform design tokens) and static copy without ontology data (localized in `panel.json` `content.messages`) move over directly. Direct business API calls, frontend calculations/judgments, hand-coded data views, and third-party UI (`el-*`, `--el-*`, `v-loading`, `element-plus`) must be rewritten per [standard](standard.md) §3.1.

## 3. Map to the ontology and product layers

Run `node <this-skill>/scripts/ontomato.mjs panel type <type-id>` to inspect existing reads and operations:

| Original element | Where it belongs |
| --- | --- |
| Customer class lists, details, forms | Generic reads `query`/`record`/`form`/`createForm` bound to official base components |
| Platform objects (`platform:*`) | Built-in platform reads and management operations |
| Business-defined counts, summary sentences, status judgments | `MetricView` or `Action` in Capability; components format only per standard §3.1 rule 4 |
| Edit, delete, approve, create, global operations | Published `Action`s (targetless `Action`s for create/global; syntax and limits in [customer ObjectType forms & Actions](panel-authoring/recipes/customer-object-forms-and-actions.md)) |
| Missing business capability | Added by the capability owner; never worked around in panel scripts |

## 4. State, components, and buttons

- **State & addresses**: follow [public state and `deepLink` rules](panel-authoring/recipes/url-parameters.md#public-state-and-deeplink-rules-authoritative-rule); read projection outputs via `usePanelOutput(member, name)` instead of writable public state.
- **Components & appearance**: follow the [component and asset reuse order](panel-authoring/recipes/component-vs-panel-responsibility.md#component-and-asset-reuse-order-authoritative-rule) and [Controls & guardrails](panel-authoring/recipes/controls-and-guardrails.md#override-official-component-appearance-with-panel-css).
- **Buttons**: follow [standard](standard.md) §3.1 rule 2 and [Layout & page header](panel-authoring/recipes/layout-and-page-header.md) to separate local `<sdk-button>`, business operation projections, and form Save/Discard (`operationDrafts` for cross-member form submission).

## 5. Entries, admission, and frame

- **Entries**: declare the `app-` ID, `/applications/<app-id>/` paths, and non-menu detail entries (`inMenu: false`, still listed in `initialOpenEntryIds`) per `ontoplato-app-builder`'s `GUIDE.md`; pass sibling entry paths via `panelUses[].inputs` into `external: true` panel state (see [URL parameters](panel-authoring/recipes/url-parameters.md)).
- **Frame panel**: omit for the default platform frame; author a custom frame only when entries share frame-level state (`frame.<name>`). Frames are omitted beside conversations.

## 6. Verification checklist

1. `panel check <app-dir>` passes with zero errors.
2. Preview and publish per `ontoplato-app-builder`'s `GUIDE.md`, then open the published entry.
3. Verify both checklists from step 1 against real data and permission denials.
4. Inspect full-page and narrow beside-conversation widths (no overflow, clean stacking, scrollable dialogs).
5. Test beside a conversation with an assistant: `observe_display`, `present` across records/tabs/create dialog, `fill_form`, and `page_action` save/delete match human behavior.

## 7. Extra pitfalls (beyond standard §3.1 examples)

| Pitfall | Correct approach |
| --- | --- |
| Passing whole row records into cell slots or doing math in slots | `ObjectList` slots receive `value`/`displayText`/`tone` only; use nested `<projection :inputs="{ target: ref }">` for row details (see [list slots and row operations](panel-authoring/recipes/list-slots-and-row-operations.md)) |
| Expecting clickable row selection without a writable public `selected` state | Declare `outputs.selected` wired to a writable public state, or navigate on `@choose` |

## 8. Example: Student Directory & Maintenance

A legacy page (direct API calls, frontend pending counts, `el-table` marking `pendingDays > 3` red, dialog/filter in private state) starts from the [list-detail-edit template](templates/list-detail-edit/README.md): expose selected student, search, and edit mode as public state (only selection and search in the address); bind list, detail, create, and save to Student generic reads and named Actions; show pending count via a MetricView projection; add delete via `OperationButton`; let the platform refresh affected lists and metrics after writes.
