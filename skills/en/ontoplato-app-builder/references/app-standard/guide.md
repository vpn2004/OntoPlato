# Decompose an Application by the OntoPlato Standard

Decompose an existing application into a checklist aligned with the OntoPlato standard, author and check panels and projections with `ontoplato-panel-builder`, then follow the [App Builder Technical Guide](../../GUIDE.md) to assemble, preview, and publish.

## Read first

Read [SKILL.md layers and permissions](../../SKILL.md#how-an-application-is-structured-and-split-across-layers) and the product-layer standard (`references/standard.md`) in `ontoplato-panel-builder`. When moving an existing page directly into the product layer, also read `references/migrate-existing-page.md` in `ontoplato-panel-builder`.

## Steps

### 1. List pages and entries to migrate

Record four items per page: path, menu label, who may enter, and available actions. List everything before decomposing.

### 2. Decompose page by page

Use the [decomposition checklist](references/decomposition.md) to produce one sheet per page, assigning every block to one of six buckets:

| On the page | Belongs to |
| --- | --- |
| How it draws and interacts (list, form, chart, button, tree) | Base component |
| A base component bound to ontology data, an operation, or an agent | Projection |
| How blocks are laid out, what is selected, and how members coordinate | Panel |
| Path, menu label, and entry admission | Application entry |
| How values are calculated, mutated, and carried out step by step | Capability layer (MetricViews, Functions, Actions, workflows) |
| Who may perform an operation and who may view which data | Governance (operation grants, row/column permissions via roles) |

Key rules (clauses in `ontoplato-panel-builder` `references/standard.md` §2.1, §3.1):

- **Decide by ontology binding, not future reuse.** Anything connected to ontology data or operations is a projection so agents can see and operate it.
- **Leave no business rules or permission checks in the UI.** Calculations, validations, and state transitions belong to Capability; who may act or view belongs to Governance.
- **Turn reusable composed blocks into panels.** Decompose only what the page actually uses today.

### 3. Map to existing platform capabilities

- Record existing ontology classes, relations, MetricViews, and Actions; list missing items as prerequisites.
- Follow `references/standard.md` §2.1.3 and `references/management-pages.md` in `ontoplato-panel-builder` for generic reads, MetricViews, Actions, and platform objects; follow `references/panel-authoring/recipes/component-vs-panel-responsibility.md` for component and asset reuse order; use `references/templates/app-frame/README.md` when entries share context.

### 4. Define the application entry table

Following [GUIDE.md Application source](../../GUIDE.md#application-source) and [SKILL.md permission questions](../../SKILL.md#how-an-application-is-structured-and-split-across-layers), list each entry's path, panel, wired inputs, menu label/group, menu visibility, and who may enter (including non-menu detail pages).

### 5. Self-check and deliverables

Verify against `ontoplato-panel-builder` `references/standard.md` §3.1: every original page action maps to a projection/operation, zero business rules or permission checks remain in panels/components, no component calls APIs directly, no selection is hardcoded, and every entry users must reach (including detail pages) has its admission decided.

Deliver three outputs: one decomposition sheet per page, a prerequisite summary (ontology, capability, governance, custom components), and the application entry table. See [examples](references/example.md).

## Common mistakes

| Mistake | Correct approach |
| --- | --- |
| Treating an entire page as one big component | A page is a panel composed of data-bound projections |
| Hardcoding "Order" inside a component | Components only draw; binding "Order" is the projection's job |
| Mutating several fields in UI code on button click | Model as one Action in Capability triggered by the button |
| Storing app-wide state like "current term" inside one page | Place it in the application frame panel and pass via entry `inputs` |
| Deciding admission only for menu entries, leaving out detail pages | Decide admission for every entry users must reach, regardless of menu visibility |
