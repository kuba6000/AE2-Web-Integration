# Theme API guide

Run `npm run build:theme-sdk` to generate the complete TypeScript declarations in
`build/theme-sdk/types/app/theme-api.d.ts`.

## Definition and mount

Export a `ThemeDefinition` containing `id`, `name`, `supportedModVersion`, `views` and
`mount(root, application, context)`. Mount once and update the DOM from subscriptions. The root belongs
to this presentation; the theme must clean up anything it attaches outside it, including stylesheets,
dialogs, document listeners, timers and observers.

`supportedModVersion` declares a major/minor line such as `1.2.x`. A mismatch produces a warning;
it does not prevent the user from selecting the theme.

`context.lifetime.signal` aborts when the presentation ends.
`context.lifetime.onCleanup(callback)` registers cleanup, including for partially failed mounts.
Register cleanup immediately after acquiring the resource.

## State and actions

### Action notifications

`application.notifications.subscribe(listener)` supplies the current transient notifications immediately
and when they change. Each entry has an `id`, `kind` (`success`, `error` or `warning`), a common translation key
in `message`, and optional `subject` and `quantity`. Treat subject text as data, never HTML.
Use `context.i18n.forLanguage(language).common(message)` for the message.

The application keeps up to three notifications across route changes and expires them automatically.
Themes choose placement and appearance, call `dismiss(id)` for a close button, and call
`pause(id, true/false)` while a notification is hovered or focused. Release any pause when unmounting.
Subscription cleanup is handled by the theme host. Notifications do not replace persistent errors,
uncertain-action guards or form validation; render those from the corresponding state fields.

### Shared state

`application.state` and the value delivered immediately by `application.subscribe(listener)` have the
same `ThemeState` contract. It includes route, grids, raw resources, selection, preferences,
capabilities, icon-pack status, refresh status, last update time, crafting, CPUs, home, history,
standing orders and network settings. State is borrowed readonly data, not a separately cloned snapshot. Derive new
arrays when presenting it. `subscribe` returns an early-unsubscribe function; host cleanup also removes
the subscription.

`itemSnapshotRevision` changes when a full terminal snapshot is accepted; SSE deltas leave it unchanged.
Themes can use it to distinguish a refreshed inventory from incremental updates.
`items` contains the current resources. Any delayed sorting or temporary empty rows belong to the theme's own view.

While the selected CPU follows live updates, `cpus.stream` reports the connection and is null otherwise.
Its `detail` changes on every update, and a busy CPU's elapsed time, time spent crafting, time shares and
rates advance about once a second without network requests, so render them from `cpus.detail` on each
state notification.

Network `settings.current` contains confirmed values and `settings.draft` contains editable values.
`settings.limits` supplies the server's `min`, `max` and `defaultValue` for stock and flow intervals
and retention days, plus the read-only `historyMaxRowsPerGrid` cap. It is null until settings load.
Use those limits for controls and validation; pass only editable fields to `settings.edit`.
Use `settings.edit('standingOrdersEnabled', value)` to pause or resume orders on this network.

Server configuration is available at `#/server-settings` only for `context.user.isAdmin`.
Hide its navigation entry for players. `state.serverSettings` contains confirmed `current` values,
an editable `draft`, `dirty`, `saving`, `saved`, `error` and `uncertain` state. It is loaded on entry,
without automatic polling. Edits survive navigation within the application; they are not stored in
the browser. The administrator password, web port, player-account access and password-free localhost
access, trusted proxies and the unauthenticated request limit cannot be edited here.

`state.serverSettings.readOnly` contains confirmed metadata: `port`, `publicMode`,
`allowNoPasswordOnLocalhost`, `trustedProxies`, `maxRequestsBeforeLoggedInPerMinute`, `adminPasswordConfigured`, `discordWebhookConfigured` and
`ntfyPasswordConfigured`. It is null until loaded, and clears on denial or application disposal.
Secret values and lengths are never returned; the configured flags only indicate whether a value is
set. Keep this metadata outside the editable draft. The HTTP write contract is
`{revision, settings, secrets?}`; `readOnly` is response-only. Values and metadata describe the active
configuration in memory. The opaque revision changes after each successful configuration load, reload
or web save. Manual file edits alone do not change the active values or revision.

Notification credentials are write-only. Use `serverSettings.editSecret(name, value)` for a replacement,
`removeSecret(name)` for explicit deletion, and `resetSecret(name)` to undo a pending credential change.
Names are `discordWebhook` and `ntfyPassword`. An empty replacement input cancels its pending change;
it never deletes the stored secret. `state.serverSettings.secretChanges` contains only pending edits:
an absent key means keep the stored value, and an empty string means explicit removal. Saving submits
these changes separately and clears their values on success. Successful reload, denial and disposal
also clear them; an unconfirmed save retains them until explicitly reconciled. Never persist these
values in browser storage or log them.

Use `serverSettings.edit(section, field, value)` and `save()` to save and apply the complete draft.
`serverSettings.reload()` explicitly discards edits and reloads the configuration. Ordinary refresh
preserves a dirty draft. A `CONFIG_CHANGED` conflict or an uncertain save retains edits and requires
an explicit reload before another save. Render these states visibly; do not retry mutations automatically.

| Service                                                                    | Purpose                                                   |
| -------------------------------------------------------------------------- | --------------------------------------------------------- |
| `refresh({ reloadDetail: true })`                                          | Explicit refresh, including an open detail view           |
| `search(value)`, `select(resource)`                                        | Set terminal search and selection                         |
| `preference(name, value)`                                                  | Save a shared browser preference                          |
| `displayIcons(enabled)`                                                    | Tell the data layer whether this presentation needs icons |
| `crafting.create(resource, quantity, automatic, lightMode, ignoreMissing)` | Calculate a plan using supported server options           |
| `crafting.recalculate(automatic, ignoreMissing)`                           | Recalculate the current plan request                      |
| `crafting.selectCpu(key)`, `submit()`, `remove()`                          | Choose CPU, start or cancel a plan                        |
| `crafting.search(value)`, `sort(value)`, `reverse()`                       | Set standard plan presentation preferences                |
| `cpus.pause(key, paused)`, `cpus.cancel(key)`                              | Operate on CPU work                                       |
| `settings.edit(field, value)`, `settings.save()`                           | Edit and save network settings                            |
| `pins.add(gridKey, itemKey, placement)`                                    | Pin a resource in the terminal or on Home                  |
| `pins.update(pinKey, update)`, `pins.remove(pinKey)`                       | Change placement, order or Home display; remove a pin      |
| `pins.addGroup(name)`, `pins.updateGroup(groupKey, update)`                | Create, rename or reorder a Home group                     |
| `pins.removeGroup(groupKey)`                                             | Move its pins to Ungrouped and remove the group            |
| `pins.refresh()`                                                         | Refresh the account's pins and Home groups                 |
| `standingOrders.setEnabled(orderKey, enabled)`, `run(orderKey)`            | Switch an order on or off; ask for an immediate check      |
| `standingOrders.remove(orderKey)`                                          | Delete an order                                            |
| `standingOrders.edit(change, resource?)`, `save()`                         | Change the open editor's draft and save it                 |
| `standingOrders.refresh()`                                                 | Read the network's orders and their status again           |

Actions retain the shared validation, capability checks, pending state and API error handling.
Render the appropriate state error fields and pending indicators. Automatic polling must not disable
unrelated actions or clear existing content. A theme supplies its own dialogs and confirmation flow.

Navigation uses the application's existing hash routes, for example `#/`,
`#/grids/<encoded-key>/items` and `#/web-settings`. `Route` and `ThemeView` expose the supported route
union. URL-encode keys. A theme's declared views affect its navigation; they do not disable server
authorization or eliminate all background data requests.

### Standing orders

The `standing-orders` view (`#/grids/<encoded-key>/standing-orders`) lists a network's standing orders.
`#/grids/<key>/standing-orders/new` opens the editor for a new order, `.../new/<itemKey>` prefills the
"Keep stocked" template for that resource and `.../<orderKey>` edits or repairs an order; `Route` carries
the open editor as `route.editor`. Run now requests a check against fresh stock; acceptance does not mean
a job has already started. A disabled network cannot accept a run.

`state.standingOrders` holds `orders`, each with a `definition` (or `invalid`, when the stored order cannot
be read), the engine's latest `status` (null until the order was first evaluated), and the `resources` the
orders refer to. Anyone with network access can manage its orders. When `gridEnabled` is false, orders
are paused and **Run now** is unavailable. When `serverEnabled` is false, users can still edit, disable
and delete orders, but cannot create, enable or run them. `checkIntervalSeconds` is the network's
stock sampling interval, which is how often orders are checked. Status values are described by
`StandingOrderStatusName`. `status.reason` is a `StandingOrderReason` code explaining the status where the
status alone does not, with its parameters in `status.resource` and `status.path`; `status.submitError` is
the crafting system's own message, which is not translated, and `status.missing` lists up to five missing
ingredients. Each ingredient carries its exact key in `resource`, plus `displayName`, `amount` and an
optional `icon`, even when absent from the catalogue. The common translation key `standingOrderStatusReason_<reason>` describes
each known code, with the values `resource` (a display name) and `option` (a crafting option name). Status is refreshed with the other views, so it follows the automatic updates preference.

While an editor is open, `state.standingOrders.editor` holds the draft, its field `errors` (message
keys by field) and a `formError`. Change it only through `standingOrders.edit(change)`; a change that
chooses a resource also passes that resource's description from `state.items`, which the application
loads once when the editor opens. Automatic updates refresh order status without streaming inventory
changes. Use `application.refresh()` to reload the catalogue. `editor.draft.rules.locked` is non-null for orders
whose conditions the flat editor cannot change safely (nested groups, amounts beyond JavaScript's exact
integers); show `editor.definition` read-only for those and leave their rules alone. `editor.dirty` says
whether the draft has unsaved edits. A refresh updates a pristine editor and preserves a dirty draft.
If a changed member was also edited elsewhere, saving reports `STANDING_ORDER_CHANGED`. Reopen the
order to start from its latest definition. Field errors and
`formError` are common translation keys: translate them with `context.i18n.forLanguage(language).common(key)`.

### Resource identity

Each inventory row in `state.items` and each row in `state.cpus.detail.items` has a nonempty
`itemKey`. Use that opaque key to preserve selection, focus and row order across snapshots
and live updates. The application applies definitions, absolute updates and removals by key.
Names and registry metadata may change or overlap. A CPU output, when present, also has
a key, as do plan entries, tracking catalogue resources and standing order resource descriptions.
Crafting history uses the same `ResourceStack` for the output. Each `ResourceTiming` has an
exact `itemKey`, so themes can match the final product even when variants share a display name.

The terminal and CPU event streams no longer send the `unkeyed` replacement array.
Clients consuming raw events should remove that handler, refresh their initial snapshot
after an upgrade and apply subsequent changes by exact key. The server omits variants
it cannot identify safely. A CPU with such an output can still report progress and
other resources, with `finalOutput` set to null. Such products do not create new
crafting history entries. A missing `baseKey` or `addonType` is independent of identity.

### Account pins

`state.pins.items` contains the current account's saved resource pins. A pin can appear in its
network's terminal, on Home, or in both places. `terminalOrder: null` disables terminal placement;
`homeOrder: null` disables Home placement. Adding or changing one placement preserves the other.
Use `pins.update(pinKey, { terminal: false })` or `{ home: false }` to disable a placement; disabling
both removes the pin.

`terminalOrder` is scoped to the pin's network and is independent of Home groups and ordering.
Use `pins.update(pinKey, { move: { placement: 'terminal', direction: 'earlier' } })` to move a terminal
pin within that network. Home display options are replaced together through `homeConfig`; copy the
current configuration before changing selected fields.

`state.pins.groups` contains the account's named Home groups, each with a stable `groupKey`, a `name`
and an `ordinal` for group order. Home groups can contain pins from several networks, independently
of the selected network. A Home pin's `homeGroupKey` identifies its group; null means Ungrouped.
Ungrouped has no entry in `state.pins.groups`. For the default Home layout, order named groups by
`ordinal`, followed by Ungrouped, and order each section's pins by `homeOrder`. `homeOrder` is local
to that group, including Ungrouped; it is not a global order across Home.

Use the group actions and pin updates as follows:

- `pins.addGroup(name)` creates a named group; `pins.updateGroup(groupKey, { name })` renames it
  without changing its identifier.
- `pins.updateGroup(groupKey, { move: 'earlier' })` moves a named group relative to other named groups;
  use `'later'` for the reverse direction.
- `pins.update(pinKey, { homeGroup: { groupKey } })` moves a Home pin into a group. Pass
  `{ homeGroup: {} }` to move it to Ungrouped. Omit `homeGroup` to preserve membership. The pin must
  have Home placement enabled; include `home: true` when enabling it in the same update. Changing
  groups appends the pin to the destination's Home order.
- `pins.update(pinKey, { move: { placement: 'home', direction: 'earlier' } })` moves a pin within its
  current group or Ungrouped. Use `'later'` for the reverse direction.
- `pins.removeGroup(groupKey)` appends its pins to Ungrouped in their existing relative order,
  retaining pin identity, display configuration and terminal placement/order.

Group actions update `state.pins.groups` and `state.pins.items` together. Render their pending and
error feedback through the same `state.pins.pending`, `state.pins.status` and `state.pins.error`
fields as other pin actions.

`state.pins.icons` supplies the atlas metadata for pin descriptions. Unavailable pins retain their
identifier and settings but have null resource/network metadata. Render an unavailable entry and
allow removal; do not keep displaying previously cached metadata after access is lost.

On Home, `state.pins.histories[pinKey][rangeMillis]` supplies recorded history for the required
ranges. `homeConfig.flowRangeMillis` selects historical flow totals independently of the chart's
`rangeMillis`; equal ranges share one result. `showRecentFlow` controls the separate recent flow
summary from `pin.recent`, which contains only that resource's detached tracking measurements.
A null recent summary or null counters mean unknown, not zero. Recent flow never starts inventory
reads or a terminal subscription. Stock values are samples with timestamps, not live inventory
counts. Pinning does not enable tracking.
The application owns request cancellation, bounded history reads and automatic refresh; themes
choose the presentation and must preserve the distinction between missing measurements and zero.

### Tracking and Archive

On a Tracking route, a null `itemKey` opens a catalog. Read the page from `state.trackingCatalog`.
The route selects resources or devices, search text, resource type, sort order, activity period,
optional device or resource scope, end time (`until`) and page cursor (`after`). Keep `until` when
paging or selecting another result. When a cursor expires, the application returns to the first
page with the same filters and displays a warning.

Resource descriptions keep the categories `ITEM`, `FLUID` and `OTHER`. An `OTHER` resource may
carry an `addonType` with a case-sensitive `id` and a display `label`. Labels can change or overlap.
Keep quantities in native units. Older history can have a null `addonType` and remains available
under `OTHER`.

Use `state.trackingCatalog.addonTypes` for the type selector. Each resource page lists the types
retained for the selected network or device before search, type filtering and pagination. To select
one type, pass `type: 'OTHER'` and its `addonType` ID to the catalog route. Clear the cursor when
changing filters. The same rules apply to archived networks.

A non-null `itemKey` opens `state.resourceHistory` for the whole network. Use `state.trackingRelated`
for the resource's known initiators or the parent device list when browsing a single device.
The chart period can differ from the catalog period. A fixed end time applies to both. On a live
network, offer a way to clear the end time and cursor together.

Only administrators and trusted local sessions can browse `#/archive`. Read the network page from
`state.archive.rows`, the storage limits from `state.archive.limits` and the link back to the index
from `state.archive.returnHref`. The Tracking and History routes under `#/archive/{gridKey}/` have
`route.archive` set. These are read-only views of persisted data and can include offline networks.
Keep archive navigation separate from live settings, pinning and terminal actions.

## Optional helpers

Available through `context.helpers`:

| Helper                                    | Behavior                                            |
| ----------------------------------------- | --------------------------------------------------- |
| `registryId(resource)`                    | Readable native registry identifier, if known       |
| `filterResources(resources, options)`     | Search plus stored/craftable and item/fluid filters |
| `sortResources(resources, options)`       | Name, quantity or identifier ordering               |
| `selectResources(resources, options)`     | Apply those filters and ordering together           |
| `selectPlanResources(resources, options)` | Search and standard plan grouping/ordering          |

Resource filtering options are `search`, `language`, `filter` (`all`, `stored`, `craftable`),
`showItems` and `showFluids`. Ordering options are `language`, `sort` (`name`, `quantity`, `id`) and
`sortOrder` (`ascending`, `descending`). Plan options use `search`, `language`, `sort`
(`name`, `quantity`, `steps`) and `sortOrder`. Set `groupByState: false` to sort a plan without state groups.

Array helpers accept readonly inputs, return new arrays and preserve resource object references and
additional theme fields. They do not mutate application state and can be used independently.

## Context services

`context.user` supplies username/admin status; `modVersion` supplies the reported mod version or null.
`logout()` performs the shared session action. Catch failures in the calling event handler.

`context.settings.get(key, fallback)`, `set(key, jsonValue)` and `remove(key)` manage theme-local browser
preferences. `set` reports whether saving succeeded; browser storage can be unavailable. Validate read
values before using them, since they can come from older theme versions or manual browser edits.

`context.i18n.register(dictionaries)` registers theme translations. `forLanguage(language)` returns
the translator/formatting service. The generated `Dictionaries` and `Translator` types describe the
available calls; raw server text must be rendered as text, not interpolated as trusted HTML.

`context.updateNotice` exposes update metadata, visibility, pending/error state, subscription and
`dismiss(snooze?)` / `skip()` actions. The theme chooses notice placement and presentation.

## Icons

Use `application.icons.observe(container, paint)` to obtain an `IconView`. Pass visible targets and
their response metadata to `update(targets, metadata)`. The host manages observation, atlas loading and
cleanup. The paint callback receives the target element and `IconSprite | null`; it supplies rendering
coordinates and image URL, while the theme chooses CSS/layout and its missing-icon appearance.
Do not persist temporary blob URLs. Explicit `dispose()` permits early release; mount cleanup also
releases observers. Call `displayIcons(false)` if your theme never renders resource icons.

For canvas rendering, `application.icons.resolve(references, metadata, signal)` loads drawable atlas
crops. The returned `icons` map uses the supplied reference objects as keys; unavailable or invalid
icons are omitted. Each value supplies `image`, `x`, `y`, `width` and `height` for `drawImage`.
Decoded images contain only the requested sprite crops, rather than retaining whole atlas pages.
Call the result's `dispose()` after drawing. Its images remain valid independently of normal icon
cache eviction; theme disposal also releases them. Aborting rejects the pending resolution.

## Crafting plan PNG export

`application.exportPlan(request, signal)` downloads one PNG and returns its actual `PlanExportLayout`.
Pass the loaded plan, icon metadata, `PlanExportSettings`, grid choice, language, translated title and
metric labels, a quantity formatter, and `PlanExportStyle` (rectangular cell geometry, font/spacing
metrics, palette, state tints and bevel colours).
The theme owns the controls and appearance. The export ignores the plan view's search and uses the
request's ordering and optional missing-only filter. It does not submit or modify the crafting plan.
An abort signal cancels the operation; unmounting the theme also cancels it.

`context.helpers` supplies `defaultPlanExportSettings`, `readPlanExportSettings(get)`,
`planExportLayout(count, settings, grid, geometry)`, `planExportRatio(width, height)`, `planExportFits(layout)` and
`smallerPlanExportLayout(layout, geometry)` for controls and size previews. Geometry supplies unscaled
cell width, cell height and header height. Layout is `null` for an
empty selection or invalid grid dimensions. Use `readPlanExportSettings(key => context.settings.get(key))`
to validate persisted `planExport.*` values independently. Store the chosen ratio, not row/column counts,
to reuse it with differently sized plans.

Exports have a 64-megapixel allocation budget and a 16384-pixel side limit. Smaller browser limits are
probed at runtime. If needed, the whole grid is scaled down while the chosen rows and columns stay
fixed; the returned layout reports the resulting resolution. Cells touch and unused final-row cells
are framed like the rest of the grid. Missing icons are optional. Catch failures and display a
translated error in the theme.

## Theme selection and package assets

`context.themes?.open()` opens the theme picker. Provide an entry in your settings or navigation.
The picker offers the built-in theme, server-installed themes and the server default.
See [recovery](packages.md#recovery) for access when a theme is unusable.

`context.assets?.url('images/logo.png')` is an optional convenience for resolving a path from the
package root, for example when setting an image's `src` from JavaScript. A bare relative DOM URL resolves
against the page URL, not the theme module. You can also use `new URL('./images/logo.png', import.meta.url)`
for a module-relative URL. Relative ES module imports and stylesheet `url(...)`/`@import` references
resolve normally from their containing files; include the referenced files in the package.

## Development host

The SDK's `./host` export provides `boot(root, definition, base?, builtinAssetBase?)` for local previews.
It initializes the API session and returns a cleanup function. The optional fourth argument sets the
asset directory for the initial theme. Use the [preview tool](../../tools/theme-preview/README.md) to
run a theme locally.
