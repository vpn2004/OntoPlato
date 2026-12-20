# Two-entry catalog → single-row `<page-header>` detail + centered create dialog

Starter for a management application with a multi-column catalog and a full-width detail. This README owns the
catalog → detail pattern. The template binds the platform type `platform:AgentDefinition`.

- **Catalog entry (`panels/template-two-entry-catalog/`)** appears in the menu with a primary `+ New …` header button.
  On row click (`@choose`), `ObjectList` navigates using entry-wired `detailPath` (`external: true` state):
  `navigate(panelAddress(instance.state.values.value.detailPath, { selected: item.primaryKey }))`. The New button sets
  `creating` (not deep-linked) to open a centered `<sdk-dialog>` mounting `createForm` with `v-if="creating"`
  (`config.actions: "create-only"`, required `/name` only); `@saved` closes the dialog and opens the new detail when a
  key is returned.
- **Detail entry (`panels/template-two-entry-detail/`)** sets `inMenu: false` and opens from the catalog or
  `?selected=<primaryKey>`. A single-row `<page-header>` holds Back, title, and `usePanelFormDraft("form")` controls;
  two cards form a `@container` grid collapsing below `850px`. Back calls
  `navigateBack(instance.state.values.value.catalogPath)` (wired from entry `inputs`), confirming unsaved edits and
  returning to the previous page (or `catalogPath` on direct open). Missing/forbidden records show in place; the form
  mounts once ready.

Both entries have `names`. Because the detail entry sets `inMenu: false`, list it in the first publish's
`initialOpenEntryIds` too; entry and admission rules are in `ontoplato-app-builder`'s `GUIDE.md`.

Closing the dialog, Back and Escape all confirm a dirty form first. Unmount closed or unavailable forms and actions with
`v-if`. Use `v-show` only to keep something mounted while it is merely hidden (as in step 3 below).

For conversational creation, the catalog's `recipes.md` tells the assistant to `present` the catalog entry with
`creating: true` and then `fill_form` on `createForm`. To start that conversation from the page, add a
`ConversationEntry` to the catalog header (see [conversation entries](../../panel-authoring/recipes/conversation-entries.md)).

## Check the application source

```sh
template="<this-skill>/references/templates/two-entry-catalog-detail"
node <this-skill>/scripts/ontomato.mjs panel check "$template"
```

After publishing through Application Builder, open `/applications/app-template-two-entry/catalog`.

## Adapt to a customer ontology class or another platform type

1. Inspect the type with `node <this-skill>/scripts/ontomato.mjs panel type <type-id>`.
   - For a customer ontology class (for example `Student`), bind the generic reads `query`, `record`, `form` and
     `createForm` listed by `panel type <class>`, an object-targeted write `Action` for edit, and a top-level targetless
     `Action` (`target: { source: "none" }`) for create. See
     [customer object forms and Actions](../../panel-authoring/recipes/customer-object-forms-and-actions.md).
   - For a platform type (for example `platform:Relationship`), bind its built-in reads and operations.
2. Add `config.columns` (and optional `valueMap` / `rowActions`) in the projection referenced by the catalog's `list` member.
3. To add Delete:
   - Add an `@ontomato/sdk:OperationButton` projection under `projections/` with an object input `target`, the owner's
     delete operation under `operations` with `target: { input: "target" }`, and
     `config: { operation: "<its local name>", hideWhenUnavailable: true }`.
   - In the detail `panel.json`, add the member `remove` with `target: { projectionId: "<that ID>" }` and
     `inputs: { target: { state: "selected" } }`.
   - In the detail `panel.mjs`, add `onDeleted(outcome)` that calls `navigateBack(instance.state.values.value.catalogPath)` when
     `outcome?.kind === "success"`, and return it from `setup`.
   - Place `<projection v-show="selectedKey && ready" slot="remove" @done="onDeleted">` in `<template #actions>`.
     A successful delete clears the `selected` state that held the removed object, so `v-show` keeps the button mounted
     until `@done` navigates. Unmount actions that are invalid in the current mode with `v-if`, or gate them with
     `usePanelOperation(..., { available })`.
4. Update IDs and the entry paths and `inputs` (`detailPath` / `catalogPath`) in `application.json` to match your application ID.

To reuse the pair in another application, see
[reuse a catalog and detail across applications](../../management-pages.md#reuse-a-catalog-and-detail-across-applications).
