import type { Api, ApiFailure } from './api.js';
import type {
    IconMetadata,
    ResourceDescription,
    ResourceResponse,
    StandingOrder,
    StandingOrderChanges,
    StandingOrderDefinition,
    StandingOrderReason,
    StandingOrderRejection,
    StandingOrderRuntime,
    StandingOrdersListing
} from './api-types.js';
import type { Translator } from './i18n.js';
import type { ReadonlyData } from './theme-api.js';
import { plainMinecraftText } from './minecraft-text.js';
import type { Notify } from './notifications.js';
import { standingOrdersHref, type Route } from './router.js';
import {
    applyChange,
    buildChanges,
    buildDefinition,
    draftFromDefinition,
    isFlat,
    keepStockedDraft,
    placeRejection,
    type DraftChange,
    type FieldErrors,
    type OrderDraft
} from './standing-order-model.js';

export type StandingOrderEditor = {
    /** The order being edited; null while creating a new one. */
    order: string | null;
    /** `missing` means the network has no such order (any more). */
    status: 'loading' | 'ready' | 'missing';
    draft: OrderDraft;
    /** What the draft is compared with; null for a new order and for repairing an unreadable one. */
    baseline: OrderDraft | null;
    /** The order's stored settings, for showing rules the editor cannot change. */
    definition: StandingOrderDefinition | null;
    /** Why the stored order cannot be read; the editor then repairs it instead of editing it. */
    invalid: StandingOrderRejection | null;
    errors: FieldErrors;
    /** A message key for a failure that belongs to no single field. */
    formError: string | null;
    saving: boolean;
    /** The draft differs from what the editor opened with. */
    dirty: boolean;
};
export type EditorCpu = { key: string; name: string; eligible: boolean };
export type StandingOrdersState = {
    status: 'idle' | 'loading' | 'ready' | 'error';
    error: string | null;
    serverEnabled: boolean;
    gridEnabled: boolean;
    canEdit: boolean;
    maxOrders: number;
    orders: StandingOrder[];
    /** Descriptions of the resources the orders and the editor refer to. */
    resources: Record<string, ResourceDescription>;
    icons: IconMetadata | null;
    /** The network's stock sampling interval, which is how often orders are checked; null while unknown. */
    checkIntervalSeconds: number | null;
    /** The network's crafting CPUs, read while an editor is open. */
    cpus: EditorCpu[];
    /** An order change is in flight; the orders stay as they were until it is answered. */
    pending: boolean;
    editor: StandingOrderEditor | null;
};

/** A change takes the engine about a tick to evaluate; one follow-up read shows its first status. */
const settleMillis = 1500;
const unconfirmed = ['NETWORK_ERROR', 'INVALID_RESPONSE', 'TIMEOUT', 'INTERNAL_ERROR'];
const gridGone = ['UNAUTHORIZED', 'GRID_NOT_FOUND'];
/** Refusals that mean the list on screen is out of date, so it is read again. */
const staleList = [
    'STANDING_ORDER_CHANGED',
    'STANDING_ORDER_NOT_FOUND',
    'STANDING_ORDER_NOT_RUNNABLE',
    'NO_PERMISSIONS'
];

/** The message for a failed standing order request; unknown failures keep their own wire status as the key. */
export function standingOrderErrorKey(status: string) {
    if (unconfirmed.includes(status)) return 'actionUnconfirmed';
    if (status === 'ITEM_NOT_FOUND') return 'standingOrderResourceUnknown';
    if (status === 'NO_PERMISSIONS') return 'standingOrderNoPermission';
    return status;
}

const statusReasons: Record<StandingOrderReason, true> = {
    WAITING_FIRST_READ: true,
    READ_FAILED: true,
    WAITING_FRESH_READ_AFTER_JOB: true,
    WAITING_READ_FOR_NEW_RESOURCES: true,
    MISSING_INGREDIENTS: true,
    CALCULATION_FAILED: true,
    CALCULATION_TIMED_OUT: true,
    SUBMIT_REJECTED: true,
    SUBMIT_ERROR: true,
    MACHINE_CPU_TOO_SMALL: true,
    UNEXPECTED_ERROR: true,
    INVALID_DEFINITION: true,
    CAPABILITY_UNAVAILABLE: true,
    UNKNOWN_RESOURCE: true,
    AMBIGUOUS_RESOURCE: true,
    NOT_CRAFTABLE: true,
    EMITTER_BACKED: true,
    AMOUNT_OVERFLOW: true,
    NOTHING_TO_ORDER: true,
    NO_IDLE_CPU: true,
    NO_IDLE_MACHINE_CPU: true,
    NO_IDLE_PLAYER_CPU: true,
    SELECTED_CPU_UNAVAILABLE: true,
    CALCULATION_SLOTS_FULL: true
};
/** Message keys of the definition members a CAPABILITY_UNAVAILABLE reason can name. */
const optionLabels: Record<string, string> = {
    'action.cpu.type': 'standingOrderCpuMachine',
    'action.options.lightMode': 'craftingLightMode',
    'action.options.ignoreMissing': 'ignoreMissing'
};

/**
 * Why an order has its status, as text: the translated reason (null when there is none or this version does not
 * know it), and the crafting system's own error message as it came.
 */
export function statusExplanation(
    runtime: ReadonlyData<StandingOrderRuntime>,
    resources: ReadonlyData<Record<string, ResourceDescription>>,
    locale: Translator
) {
    const { common: t } = locale;
    const { reason, resource, path } = runtime;
    if (runtime.status === 'WAITING_FOR_CRAFTING')
        return { reason: t('standingOrderWaitingForCraftingHelp'), submitError: runtime.submitError };
    const resourceName = resource === null ? '' : (resources[resource]?.displayName ?? resource);
    const option =
        path === null
            ? ''
            : Object.hasOwn(optionLabels, path)
              ? t(optionLabels[path])
              : path.startsWith('trigger') && path.endsWith('.type')
                ? t('conditionIdlePlayerCpus')
                : path;
    return {
        reason:
            reason !== null && Object.hasOwn(statusReasons, reason)
                ? t(`standingOrderStatusReason_${reason}`, { resource: plainMinecraftText(resourceName), option })
                : null,
        submitError: runtime.submitError
    };
}

// Preserve the stored tree (including single-child groups) and omit the listing's null placeholders.
function originalMembers(definition: StandingOrderDefinition | null, changes: StandingOrderChanges) {
    if (!definition) return null;
    const keys = Object.keys(changes) as (keyof StandingOrderDefinition)[];
    const members = Object.fromEntries(keys.map((key) => [key, definition[key]]));
    return JSON.stringify(members, (_key, value: unknown) => (value === null ? undefined : value));
}

/** The network's standing orders and the editor draft; the engine's status is read, never computed here. */
export function createStandingOrders(
    api: Api,
    changed: () => void,
    iconsEnabled: () => boolean,
    notify: Notify,
    cpuSelectionMode: boolean
) {
    const state: StandingOrdersState = {
        status: 'idle',
        error: null,
        serverEnabled: true,
        gridEnabled: true,
        canEdit: false,
        maxOrders: 0,
        orders: [],
        resources: {},
        icons: null,
        checkIntervalSeconds: null,
        cpus: [],
        pending: false,
        editor: null
    };
    let route: Route = { view: 'home', gridKey: null };
    let generation = 0;
    let readGeneration = 0;
    let request: AbortController | undefined;
    let reading: Promise<void> | undefined;
    let settle: ReturnType<typeof setTimeout> | undefined;
    let disposed = false;
    /** Descriptions of resources chosen in the editor, which a listing does not carry until the order is saved. */
    let chosen: Record<string, ResourceDescription> = {};
    let cpusRead = false;
    /** The listing was read after the current route was entered, so an order missing from it is really gone. */
    let fresh = false;
    /** The draft the editor opened with, for telling whether it was changed. */
    let opened: OrderDraft | null = null;
    const gridKey = () => (route.view === 'standing-orders' ? route.gridKey : null);

    function cancelRead() {
        readGeneration++;
        request?.abort();
        reading = undefined;
    }
    function cancel() {
        generation++;
        cancelRead();
    }
    function clearListing() {
        Object.assign(state, {
            status: route.view === 'standing-orders' ? 'loading' : 'idle',
            error: null,
            orders: [],
            resources: {},
            icons: null,
            checkIntervalSeconds: null,
            cpus: [],
            canEdit: false,
            maxOrders: 0
        });
        chosen = {};
        cpusRead = false;
    }
    function resetEditor() {
        state.editor =
            route.view === 'standing-orders' && route.editor
                ? {
                      order: route.editor.order,
                      status: 'loading',
                      draft: keepStockedDraft(null, cpuSelectionMode),
                      baseline: null,
                      definition: null,
                      invalid: null,
                      errors: {},
                      formError: null,
                      saving: false,
                      dirty: false
                  }
                : null;
    }
    function initEditor() {
        const editor = state.editor;
        if (!editor || route.view !== 'standing-orders' || !route.editor) return;
        if (route.editor.order === null) {
            if (editor.status !== 'loading') return;
            editor.draft = keepStockedDraft(route.editor.itemKey, cpuSelectionMode);
            opened = editor.draft;
            editor.status = 'ready';
            return;
        }
        if (!fresh) return;
        const wanted = route.editor.order;
        const order = state.orders.find((entry) => entry.orderKey === wanted);
        if (!order) {
            editor.status = 'missing';
            return;
        }
        if (editor.dirty || editor.saving) return;
        editor.invalid = order.invalid;
        editor.definition = order.definition;
        editor.baseline = null;
        if (order.definition) {
            editor.baseline = draftFromDefinition(order.definition);
            editor.draft = editor.baseline;
        } else {
            // A repair is saved as a whole order; with the server switch off it can only be saved switched off.
            editor.draft = { ...keepStockedDraft(null, cpuSelectionMode), enabled: state.serverEnabled };
        }
        opened = editor.draft;
        editor.status = 'ready';
    }
    function accept({ data, icons }: ResourceResponse<StandingOrdersListing>) {
        fresh = true;
        Object.assign(state, {
            status: 'ready',
            error: null,
            serverEnabled: data.serverEnabled,
            gridEnabled: data.gridEnabled,
            canEdit: data.canEdit,
            maxOrders: data.maxOrders,
            orders: data.orders,
            resources: { ...chosen, ...data.resources },
            icons
        });
        initEditor();
    }
    function block(error: string | null) {
        clearTimeout(settle);
        cancel();
        clearListing();
        if (error === 'NO_PERMISSIONS' || (error !== null && gridGone.includes(error))) {
            resetEditor();
            opened = null;
        }
        Object.assign(state, { status: 'error', error, pending: false });
        changed();
    }
    function failed(caught: unknown, version: number) {
        const error = caught as ApiFailure;
        if (version !== generation || error.name === 'AbortError') return null;
        return error.status || 'NETWORK_ERROR';
    }
    /** Interval and CPUs only decorate the page, so their failures leave the page as it is. */
    async function details(readVersion: number, signal: AbortSignal, automatic: boolean) {
        const key = gridKey();
        if (!key) return;
        const tasks: Promise<void>[] = [];
        if (!automatic || state.checkIntervalSeconds === null)
            tasks.push(
                api.settings(key, signal).then(
                    (settings) => {
                        if (readVersion === readGeneration)
                            state.checkIntervalSeconds = settings.stockSampleIntervalSeconds;
                    },
                    () => {}
                )
            );
        if (state.editor && (!automatic || !cpusRead))
            tasks.push(
                api.cpus(key, signal).then(
                    ({ data }) => {
                        if (readVersion !== readGeneration) return;
                        cpusRead = true;
                        state.cpus = Object.entries(data).map(([cpu, info]) => ({
                            key: cpu,
                            name: info.name,
                            eligible: info.acceptsPlayerJobs && info.selectionMode !== 'AUTOMATION_ONLY'
                        }));
                    },
                    () => {}
                )
            );
        await Promise.all(tasks);
    }
    async function refresh(automatic = false, allowWhileSaving = false) {
        const key = gridKey();
        if (disposed || !key || state.pending || (!allowWhileSaving && state.editor?.saving)) return;
        if (reading) return reading;
        const version = generation;
        const readVersion = readGeneration;
        request = new AbortController();
        const signal = request.signal;
        if (state.status !== 'ready') state.status = 'loading';
        changed();
        reading = (async () => {
            try {
                const [result] = await Promise.all([
                    api.standingOrders(key, signal, iconsEnabled()),
                    details(readVersion, signal, automatic)
                ]);
                if (readVersion !== readGeneration) return;
                accept(result);
            } catch (caught) {
                if (readVersion !== readGeneration) return;
                const status = failed(caught, version);
                if (status !== null) block(status);
            } finally {
                if (readVersion === readGeneration) {
                    reading = undefined;
                    changed();
                }
            }
        })();
        return reading;
    }
    function scheduleSettle() {
        clearTimeout(settle);
        settle = setTimeout(() => void refresh(true), settleMillis);
    }
    /** Runs one change of the orders; the answer replaces the whole list. */
    async function mutate(
        action: (key: string) => Promise<ResourceResponse<StandingOrdersListing> | null>,
        success: { message: string; subject?: string; settle: boolean }
    ) {
        const key = gridKey();
        if (disposed || !key || state.pending || state.status !== 'ready') return null;
        cancel();
        const version = generation;
        state.pending = true;
        changed();
        try {
            const result = await action(key);
            if (disposed) return null;
            if (version !== generation) {
                // The view moved on meanwhile; the change still happened, so it is reported and its status read.
                notify({ kind: 'success', message: success.message, subject: success.subject });
                if (success.settle && gridKey() === key) scheduleSettle();
                return null;
            }
            if (result) accept(result);
            notify({ kind: 'success', message: success.message, subject: success.subject });
            if (success.settle) scheduleSettle();
            return { ok: true as const };
        } catch (caught) {
            const status = failed(caught, version);
            if (status === null) return null;
            // A refused change may only revoke writing. Refresh the listing to establish read access.
            if (status === 'NO_PERMISSIONS') state.canEdit = false;
            else if (gridGone.includes(status)) block(status);
            return { ok: false as const, status, data: (caught as ApiFailure).data };
        } finally {
            if (version === generation) {
                state.pending = false;
                changed();
            }
        }
    }
    async function mutateFromList(action: Parameters<typeof mutate>[0], success: Parameters<typeof mutate>[1]) {
        const outcome = await mutate(action, success);
        if (outcome && !outcome.ok && !gridGone.includes(outcome.status)) {
            notify({ kind: 'error', message: standingOrderErrorKey(outcome.status) });
            if (staleList.includes(outcome.status)) void refresh();
        }
    }
    const subject = (key: string) => state.orders.find((order) => order.orderKey === key)?.definition?.name;
    return {
        state,
        refresh,
        block,
        route(next: Route) {
            cancel();
            const sameNetwork =
                route.view === 'standing-orders' && next.view === 'standing-orders' && route.gridKey === next.gridKey;
            route = next;
            fresh = false;
            opened = null;
            state.pending = false;
            if (!sameNetwork) {
                clearTimeout(settle);
                clearListing();
            }
            resetEditor();
            if (!state.editor) {
                state.cpus = [];
                cpusRead = false;
            }
            if (sameNetwork && state.status === 'ready') initEditor();
        },
        invalidateIcons() {
            // Only the read is outdated; a change in flight still has to deliver its answer.
            cancelRead();
            state.icons = null;
        },
        setEnabled: (order: string, enabled: boolean) =>
            mutateFromList((key) => api.updateStandingOrder(key, order, { enabled }, iconsEnabled()), {
                message: enabled ? 'standingOrderEnabled' : 'standingOrderDisabled',
                subject: subject(order),
                settle: enabled
            }),
        run: (order: string) =>
            mutateFromList((key) => api.runStandingOrder(key, order), {
                message: 'standingOrderRunRequested',
                subject: subject(order),
                settle: true
            }),
        remove: (order: string) =>
            mutateFromList((key) => api.deleteStandingOrder(key, order, iconsEnabled()), {
                message: 'standingOrderDeleted',
                subject: subject(order),
                settle: false
            }),
        /** Applies an editor change. A chosen resource is remembered so its name can be shown before saving. */
        edit(change: DraftChange, resource?: ResourceDescription) {
            const editor = state.editor;
            if (!editor || editor.status !== 'ready' || editor.saving) return;
            if (resource?.itemKey) {
                // The live item's page index belongs to the terminal response, not the standing orders atlas.
                const fallback = { ...resource, icon: null };
                const previous = chosen[resource.itemKey];
                chosen[resource.itemKey] = fallback;
                if (!state.resources[resource.itemKey] || state.resources[resource.itemKey] === previous)
                    state.resources = { ...state.resources, [resource.itemKey]: fallback };
            }
            editor.draft = applyChange(editor.draft, change);
            editor.dirty = JSON.stringify(editor.draft) !== JSON.stringify(opened);
            editor.errors = {};
            editor.formError = null;
            changed();
        },
        async save() {
            const editor = state.editor;
            const key = gridKey();
            if (!editor || !key || editor.status !== 'ready' || editor.saving || state.pending || !state.canEdit)
                return;
            const order = editor.order;
            if (order === null && !state.serverEnabled) return;
            const refuse = (errors: FieldErrors) => {
                editor.errors = errors;
                editor.formError = null;
                changed();
            };
            let send: ((grid: string) => Promise<ResourceResponse<StandingOrdersListing>>) | undefined;
            if (order === null && isFlat(editor.draft)) {
                const built = buildDefinition(editor.draft);
                if (!built.ok) return refuse(built.errors);
                send = (grid) => api.createStandingOrder(grid, built.value, iconsEnabled());
            } else if (order !== null) {
                const built = editor.baseline
                    ? buildChanges(editor.baseline, editor.draft)
                    : isFlat(editor.draft)
                      ? buildDefinition(editor.draft)
                      : null;
                if (!built) return;
                if (!built.ok) return refuse(built.errors);
                if (editor.baseline && !Object.keys(built.value).length) {
                    location.hash = standingOrdersHref(key);
                    return;
                }
                const current = state.orders.find((entry) => entry.orderKey === order)?.definition;
                const original = originalMembers(editor.definition, built.value);
                if (current === undefined || originalMembers(current, built.value) !== original) {
                    editor.formError = 'STANDING_ORDER_CHANGED';
                    changed();
                    return;
                }
                const patch =
                    original === null
                        ? { ...built.value, expectedInvalid: true as const }
                        : { ...built.value, expected: JSON.parse(original) as StandingOrderChanges };
                send = (grid) => api.updateStandingOrder(grid, order, patch, iconsEnabled());
            }
            if (!send) return;
            editor.errors = {};
            editor.formError = null;
            editor.saving = true;
            const name = editor.draft.name.trim();
            const known = new Set(state.orders.map((entry) => entry.orderKey));
            const outcome = await mutate(send, { message: 'standingOrderSaved', subject: name, settle: true });
            if (state.editor !== editor) return;
            if (!outcome) {
                editor.saving = false;
                changed();
                return;
            }
            if (outcome.ok) {
                editor.saving = false;
                location.hash = standingOrdersHref(key);
                return;
            }
            const rejection =
                outcome.status === 'INVALID_STANDING_ORDER' ? (outcome.data as StandingOrderRejection | null) : null;
            const placed = rejection && placeRejection(rejection, editor.draft);
            if (placed?.field) editor.errors = { [placed.field]: placed.message };
            else editor.formError = placed?.message ?? standingOrderErrorKey(outcome.status);
            if (order === null && unconfirmed.includes(outcome.status)) {
                // The create may have committed; keep saving locked until the follow-up read finishes.
                changed();
                try {
                    let checkedRead: number;
                    do {
                        checkedRead = readGeneration;
                        await refresh(false, true);
                        // Icon changes cancel reads independently of saves. Their replacement must also settle.
                    } while (state.editor === editor && state.status === 'ready' && checkedRead !== readGeneration);
                    if (state.editor === editor && state.orders.some((entry) => !known.has(entry.orderKey))) {
                        editor.formError = 'standingOrderCreateUnconfirmed';
                    }
                } finally {
                    if (state.editor === editor) {
                        editor.saving = false;
                        changed();
                    }
                }
                return;
            }
            editor.saving = false;
            changed();
            if (staleList.includes(outcome.status)) void refresh();
        },
        dispose() {
            disposed = true;
            cancel();
            clearTimeout(settle);
            state.orders = [];
            state.editor = null;
        }
    };
}
