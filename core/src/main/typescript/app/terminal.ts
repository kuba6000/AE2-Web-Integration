import { createDatabase, type DatabaseState } from './database.js';
import { createArchive, type ArchiveState } from './archive.js';
import { createTrackingCatalog, type TrackingCatalogState } from './tracking-catalog.js';
import { createPins, type PinsState } from './pins.js';
import { createStandingOrders, type StandingOrdersState } from './standing-orders.js';
import { createServerSettings, type ServerSettingsState } from './server-settings.js';
import { isArchive, parentDevices, resourceDevices, trackingCatalogHref, trackingHref, type Route } from './router.js';
import type {
    Grid,
    StoredResource,
    IconMetadata,
    GridSettings,
    ApplicationContext,
    TerminalDelta,
    StoredResourceUpdate
} from './api-types.js';
import type { RecentTracking } from './api-types.js';
import type { createIconLoader } from './icons.js';
import type { Preferences, createPreferences } from './preferences.js';
import type { CraftingState } from './crafting.js';
import type { CpuState } from './cpus.js';
import type { HistoryState } from './history.js';
import type { SettingsState } from './settings.js';
import type { Api, ApiFailure } from './api.js';
import { createCrafting } from './crafting.js';
import { createPlanExporter } from './plan-export.js';
import { createCpuMonitor } from './cpus.js';
import { createHistory } from './history.js';
import { createResourceHistory, type ResourceHistoryState } from './resource-history.js';
import { createLiveStream, type LiveStreamState } from './live-stream.js';
import { createGridSettings } from './settings.js';
import { createNetworkStatus, type NetworkStatusState } from './network-status.js';
import { createNotifications } from './notifications.js';

export type TerminalStreamState = LiveStreamState;
/** Timing-only CPU updates still deliver complete state; themes can skip unrelated presentation. */
export type TerminalUpdateHint = 'cpu-timing';

export type TerminalData = {
    capabilities: ApplicationContext['capabilities'];
    route: Route;
    grids: Grid[];
    gridStatus: 'loading' | 'ready' | 'error';
    gridError: string | null;
    items: StoredResource[];
    itemSnapshotRevision: number;
    itemIcons: IconMetadata | null;
    iconPack: { available: boolean | null; hasAnimations: boolean; status: 'loading' | 'ready' | 'error' };
    itemStatus: 'idle' | 'loading' | 'ready' | 'error';
    itemError: string | null;
    refreshing: boolean;
    updatedAt: number | null;
    stream: TerminalStreamState | null;
    search: string;
    selected: StoredResource | null;
    preferences: Preferences;
};
export type TerminalState = TerminalData & {
    readonly refreshingView: boolean;
    selectedGridKey: string | null;
    crafting: CraftingState;
    cpus: CpuState;
    history: HistoryState;
    trackingCatalog: TrackingCatalogState;
    trackingRelated: TrackingCatalogState;
    archive: ArchiveState;
    database: DatabaseState;
    resourceHistory: ResourceHistoryState;
    recent: RecentTracking | null;
    settings: SettingsState;
    networkStatus: NetworkStatusState;
    serverSettings: ServerSettingsState;
    pins: PinsState;
    standingOrders: StandingOrdersState;
};

function applyGridSettings(grid: Grid, saved: GridSettings) {
    grid.name = saved.name;
    grid.isTrackingEnabled = saved.isTracked;
    grid.isStorageTracked = saved.isStorageTracked;
    grid.isFlowTracked = saved.isFlowTracked;
    grid.deviceFlowTracked = saved.deviceFlowTracked;
}

/** Shared state/actions for terminal renderers; a theme does not own requests or refresh timers. */
export function createTerminal(
    api: Api,
    preferences: ReturnType<typeof createPreferences>,
    icons: ReturnType<typeof createIconLoader>,
    capabilities: ApplicationContext['capabilities'],
    isAdmin = false
) {
    const notifications = createNotifications();
    let iconsEnabled = false;
    let selectedHistoryRange: number | undefined;
    const listeners = new Set<(state: TerminalState, hint?: TerminalUpdateHint) => void>();
    let gridRequest: AbortController | undefined;
    let itemRequest: AbortController | undefined;
    let iconRequest: AbortController | undefined;
    let iconPackId: string | null = null;
    let serial = 0;
    let disposed = false;
    let timer: ReturnType<typeof setTimeout> | undefined;
    let refreshingGrids: Promise<void> | null = null;
    let refreshingAutomatically = false;
    const discoveryUpdates = new Map<string, GridSettings>();
    const notify = (hint?: TerminalUpdateHint) => {
        if (!disposed) for (const listener of listeners) listener(state, hint);
    };
    const crafting = createCrafting(
        api,
        () => {
            if (
                state.route.view === 'items' &&
                ['NO_PERMISSIONS', 'GRID_NOT_FOUND'].includes(crafting.state.error ?? '')
            ) {
                invalidateItems();
                state.itemStatus = 'error';
                state.itemError = crafting.state.error ?? null;
            }
            notify();
            schedule();
        },
        () => iconsEnabled && state.iconPack.available === true,
        preferences,
        notifications.publish
    );
    const cpus = createCpuMonitor(
        api,
        () => {
            notify();
            schedule();
        },
        () => iconsEnabled && state.iconPack.available === true,
        notifications.publish,
        { enabled: () => state.preferences.autoRefresh, updated: notify }
    );
    const history = createHistory(
        api,
        () => {
            notify();
            schedule();
        },
        () => iconsEnabled && state.iconPack.available === true
    );
    const trackingCatalog = createTrackingCatalog(api, notify, () => iconsEnabled && state.iconPack.available === true);
    const trackingRelated = createTrackingCatalog(api, notify, () => false);
    const archive = createArchive(api, notify);
    const resourceHistory = createResourceHistory(
        api,
        notify,
        () => iconsEnabled && state.iconPack.available === true,
        (range, until, reload) => {
            const route = state.route;
            if (route.view !== 'tracking' || route.itemKey === null) return;
            if (state.resourceHistory.status !== 'ready') trackingRelated.clear();
            void trackingRelated.load(
                resourceDevices(route.gridKey, route.itemKey, range, until, route.archive),
                reload
            );
        }
    );
    const pins = createPins(
        api,
        notify,
        () => iconsEnabled && state.iconPack.available === true,
        notifications.publish
    );
    const standingOrders = createStandingOrders(
        api,
        () => {
            notify();
            schedule();
        },
        () => iconsEnabled && state.iconPack.available === true,
        notifications.publish,
        capabilities.cpuSelectionMode === true
    );
    const networkStatus = createNetworkStatus(api, notify);
    let statusRequested = false;
    const settings = createGridSettings(
        api,
        () => {
            if (settings.state.error === 'NO_PERMISSIONS' || settings.state.error === 'GRID_NOT_FOUND')
                networkStatus.clear();
            notify();
            schedule();
        },
        (key, saved) => {
            if (refreshingGrids) discoveryUpdates.set(key, saved);
            for (const grid of state.grids) if (grid.key === key) applyGridSettings(grid, saved);
            notify();
        },
        notifications.publish
    );

    const database = createDatabase(api, notify);
    const serverSettings = createServerSettings(api, notify, isAdmin);
    const state: TerminalState = {
        get refreshingView() {
            return refreshingGrids !== null;
        },
        capabilities,
        route: { view: 'home', gridKey: null },
        selectedGridKey: null,
        grids: [],
        gridStatus: 'loading',
        gridError: null,
        items: [],
        itemSnapshotRevision: 0,
        itemIcons: null,
        iconPack: { available: null, hasAnimations: false, status: 'loading' },
        itemStatus: 'idle',
        itemError: null,
        refreshing: false,
        updatedAt: null,
        stream: null,
        search: '',
        selected: null,
        preferences: preferences.values,
        crafting: crafting.state,
        cpus: cpus.state,
        history: history.state,
        trackingCatalog: trackingCatalog.state,
        trackingRelated: trackingRelated.state,
        archive: archive.state,
        database: database.state,
        resourceHistory: resourceHistory.state,
        recent: null,
        pins: pins.state,
        standingOrders: standingOrders.state,
        settings: settings.state,
        networkStatus: networkStatus.state,
        serverSettings: serverSettings.state
    };

    const editingOrder = () => state.route.view === 'standing-orders' && state.route.editor !== null;
    const wantsItems = () => state.route.view === 'items' || editingOrder();
    const liveItems = () => state.route.view === 'items' && state.preferences.autoRefresh;
    const live = createLiveStream<StoredResource, StoredResourceUpdate, TerminalDelta>({
        enabled: liveItems,
        rows: () => state.items,
        icons: () => state.itemIcons,
        section(delta) {
            if (delta.recent) {
                state.recent = {
                    ...delta.recent,
                    resources: { ...state.recent?.resources, ...delta.recent.resources }
                };
            }
            if (state.recent) for (const removed of delta.removed) delete state.recent.resources[removed];
        },
        status(next) {
            state.stream = next;
            if (next?.status === 'live') state.itemError = null;
        },
        apply({ rows, icons }) {
            if (rows) {
                state.items = rows.all;
                state.selected = state.selected?.itemKey ? (rows.keyed.get(state.selected.itemKey) ?? null) : null;
                if (!state.selected) resourceHistory.clear();
            }
            if (icons) state.itemIcons = icons;
            state.updatedAt = Date.now();
        },
        failed(confirmed) {
            if (!confirmed) state.itemError = 'NETWORK_ERROR';
        },
        changed: notify,
        resync() {
            void loadItems();
        }
    });

    function restoreSelectedGrid() {
        const key =
            (!isArchive(state.route) && state.route.gridKey) ||
            state.selectedGridKey ||
            preferences.values.selectedGridKey;
        state.selectedGridKey = state.grids.some((grid) => grid.key === key) ? key : null;
        if (state.selectedGridKey && state.selectedGridKey !== preferences.values.selectedGridKey)
            preferences.set('selectedGridKey', state.selectedGridKey);
    }

    function isTransientFailure(status: string) {
        return [
            'NETWORK_ERROR',
            'INTERNAL_ERROR',
            'SERVER_BUSY',
            'SERVER_STOPPING',
            'TIMEOUT',
            'TOO_MANY_REQUESTS'
        ].includes(status);
    }

    function invalidateItems() {
        live.stop();
        resourceHistory.clear();
        serial++;
        itemRequest?.abort();
        state.items = [];
        state.recent = null;
        state.itemIcons = null;
        state.selected = null;
        selectedHistoryRange = undefined;
        state.itemStatus = 'idle';
        state.itemError = null;
        state.updatedAt = null;
        state.refreshing = false;
    }
    async function loadItems(automatic = false) {
        const key = state.route.gridKey;
        if (disposed || !wantsItems() || !key || state.gridStatus !== 'ready') return;
        if (!state.grids.some((grid) => grid.key === key)) {
            invalidateItems();
            state.itemStatus = 'error';
            state.itemError = 'GRID_NOT_FOUND';
            notify();
            return;
        }
        // A picker uses one catalogue per visit. Status polls do not retry failures or replace its search results.
        if (automatic && editingOrder() && state.itemStatus !== 'idle') return;
        const recovering = state.stream?.status === 'connecting' && state.itemStatus === 'ready';
        live.stop();
        if (recovering) state.stream = { status: 'connecting', lastEventAt: null };
        itemRequest?.abort();
        const request = new AbortController();
        itemRequest = request;
        const version = ++serial;
        state.refreshing = true;
        if (state.itemStatus !== 'ready') state.itemStatus = 'loading';
        if (!recovering) state.itemError = null;
        notify();
        try {
            const subscribe = liveItems();
            const withIcons = iconsEnabled && (!subscribe || state.iconPack.available === true);
            const result = await api.items(key, request.signal, withIcons, subscribe);
            if (disposed || version !== serial) return;
            const items = result.data;
            state.itemIcons = result.icons;
            state.items = items;
            state.itemSnapshotRevision++;
            state.recent = result.recent ?? null;
            state.selected = state.selected
                ? items.find((item) => item.itemKey && item.itemKey === state.selected?.itemKey) || null
                : null;
            state.itemStatus = 'ready';
            state.updatedAt = Date.now();
            live.start(
                result,
                (subscription, handlers) =>
                    api.itemEvents(key, subscription, iconsEnabled && state.iconPack.available === true, handlers),
                () => !disposed && version === serial
            );
            if (!live.active || !liveItems()) {
                state.stream = null;
                state.itemError = null;
            }
            if (state.selected?.itemKey && resourceHistory.state.status === 'idle')
                await resourceHistory.select(key, state.selected.itemKey, selectedHistoryRange);
            else if (state.selected) await resourceHistory.refresh(automatic);
            else resourceHistory.clear();
        } catch (caught) {
            const error = caught as ApiFailure;
            if (disposed || version !== serial || error.name === 'AbortError') return;
            const status = error.status || 'NETWORK_ERROR';
            if (recovering && isTransientFailure(status)) {
                state.itemError = status;
                return;
            }
            live.stop();
            resourceHistory.clear();
            state.items = [];
            state.recent = null;
            state.itemIcons = null;
            state.selected = null;
            state.updatedAt = null;
            state.itemStatus = 'error';
            state.itemError = error.status || 'NETWORK_ERROR';
            if (['NO_PERMISSIONS', 'GRID_NOT_FOUND'].includes(state.itemError)) {
                crafting.block(state.itemError);
                pins.block(state.itemError);
            }
        } finally {
            if (!disposed && version === serial) {
                state.refreshing = false;
                notify();
            }
        }
    }
    async function refreshIconPack(failedPackId?: string) {
        if (disposed) return;
        iconRequest?.abort();
        const request = new AbortController();
        iconRequest = request;
        try {
            const pack = await api.iconPack(request.signal);
            if (disposed || request !== iconRequest) return;
            if (typeof pack?.available !== 'boolean') throw new Error('Invalid icon availability');
            // Plain reads already requested mappings even if pack discovery finished later.
            const reloadItemsForPack = iconsEnabled && (liveItems() || state.iconPack.available !== null);
            // The failed page can belong to an older inventory than the last discovery.
            const staleMappings = failedPackId !== undefined && failedPackId !== pack.packId;
            const changed =
                (state.iconPack.available === true) !== pack.available ||
                (pack.available && (iconPackId !== pack.packId || staleMappings));
            state.iconPack = { available: pack.available, hasAnimations: pack.hasAnimations, status: 'ready' };
            iconPackId = pack.packId;
            networkStatus.setIconPack(pack.available ? pack.packId : null);
            icons.enabled(iconsEnabled && pack.available);
            if (changed) {
                if (reloadItemsForPack) state.itemIcons = null;
                cpus.invalidateIcons();
                crafting.invalidateIcons();
                history.invalidateIcons();
                if (iconsEnabled) trackingCatalog.invalidateIcons();
                resourceHistory.invalidateIcons();
                pins.invalidateIcons();
                standingOrders.invalidateIcons();
            }
            notify();
            if (changed) {
                if (reloadItemsForPack) void loadItems();
                void loadCpus();
                void loadCrafting();
                if (state.route.view === 'history') void loadHistory();
                if (iconsEnabled) void loadTrackingCatalog(true);
                void resourceHistory.refresh();
                void pins.refresh();
                void loadStandingOrders();
            }
        } catch (caught) {
            if (disposed || request !== iconRequest || (caught as ApiFailure).name === 'AbortError') return;
            // A transient discovery failure must not replace the last confirmed capability.
            state.iconPack = { ...state.iconPack, status: 'error' };
            notify();
        }
    }
    function schedule() {
        clearTimeout(timer);
        if (
            disposed ||
            state.route.view === 'database' ||
            state.route.view === 'server-settings' ||
            isArchive(state.route)
        )
            return;
        if (crafting.pending) timer = setTimeout(() => crafting.refresh(), 1000);
        else if (state.preferences.autoRefresh) timer = setTimeout(() => refresh({ automatic: true }), 5000);
    }
    function loadCrafting() {
        if (!crafting.active || state.gridStatus !== 'ready') return;
        if (!state.grids.some((grid) => grid.key === state.route.gridKey)) crafting.block('GRID_NOT_FOUND');
        else return crafting.refresh();
    }
    function loadCpus(automatic = false) {
        if (state.route.view !== 'cpus' || state.gridStatus !== 'ready') return;
        if (!state.grids.some((grid) => grid.key === state.route.gridKey)) cpus.block('GRID_NOT_FOUND');
        else return cpus.refresh(automatic);
    }
    function loadHistory(reloadDetail = false) {
        if (state.route.view !== 'history') return;
        if (state.route.archive) return history.refresh(reloadDetail);
        if (state.gridStatus !== 'ready') return;
        if (!state.grids.some((grid) => grid.key === state.route.gridKey)) history.block('GRID_NOT_FOUND');
        else return history.refresh(reloadDetail);
    }
    function catalogAddress(route: Route) {
        if (route.view !== 'tracking') return null;
        const catalog = route.itemKey === null ? route : route.catalog;
        return catalog ? trackingCatalogHref(route.gridKey, catalog) : null;
    }
    function deviceListAddress(route: Route) {
        return route.view === 'tracking' && route.itemKey === null && route.deviceId
            ? trackingCatalogHref(route.gridKey, parentDevices(route))
            : null;
    }
    function loadTrackingChart(automatic?: boolean) {
        const route = state.route;
        if (
            route.view !== 'tracking' ||
            route.itemKey === null ||
            (!route.archive && !state.grids.some((grid) => grid.key === route.gridKey))
        )
            return;
        if (automatic !== undefined && resourceHistory.state.status !== 'idle')
            return resourceHistory.refresh(automatic);
        const { gridKey, itemKey, chartRange, catalog, archive } = route;
        return resourceHistory.select(
            gridKey,
            itemKey,
            chartRange ?? (catalog ? catalog.minutes * 60000 : undefined),
            route.until,
            archive
        );
    }
    function restartTrackingPage(parent = false) {
        const route = state.route;
        if (route.view !== 'tracking') return;
        const { gridKey, itemKey } = route;
        const catalog = itemKey === null ? route : route.catalog;
        if (!catalog) return;
        const first =
            parent && route.itemKey === null
                ? { ...catalog, back: trackingCatalogHref(gridKey, { ...parentDevices(route), after: null }) }
                : { ...catalog, after: null };
        notifications.publish({ kind: 'warning', message: 'STALE_CURSOR' });
        location.replace(
            itemKey === null
                ? trackingCatalogHref(gridKey, first)
                : trackingHref(gridKey, itemKey, first, route.chartRange)
        );
    }
    function loadTrackingCatalog(manual = false) {
        const route = state.route;
        if (route.view !== 'tracking' || (!route.archive && state.gridStatus !== 'ready')) return;
        if (!route.archive && !state.grids.some((grid) => grid.key === route.gridKey)) {
            invalidateItems();
            trackingCatalog.clear('GRID_NOT_FOUND');
            trackingRelated.clear('GRID_NOT_FOUND');
            return;
        }
        const catalog = route.itemKey === null ? route : route.catalog;
        if (!catalog) return;
        if (route.itemKey === null && route.deviceId) {
            void trackingRelated.load(
                { ...parentDevices(route), view: 'tracking', itemKey: null, gridKey: route.gridKey },
                manual,
                () => restartTrackingPage(true)
            );
        }
        return trackingCatalog.load(
            { ...catalog, view: 'tracking', itemKey: null, gridKey: route.gridKey },
            manual,
            restartTrackingPage
        );
    }
    function loadStandingOrders(automatic = false) {
        if (state.route.view !== 'standing-orders' || state.gridStatus !== 'ready') return;
        if (!state.grids.some((grid) => grid.key === state.route.gridKey)) standingOrders.block('GRID_NOT_FOUND');
        else return standingOrders.refresh(automatic);
    }
    function loadSettings() {
        if (state.route.view !== 'settings') return;
        if (state.gridStatus === 'error') {
            settings.block(state.gridError);
            return;
        }
        if (state.gridStatus !== 'ready') return;
        const grid = state.grids.find((grid) => grid.key === state.route.gridKey);
        if (!grid) {
            statusRequested = false;
            settings.block('GRID_NOT_FOUND');
        } else {
            // Discovery polls refresh settings, but only navigation and explicit refresh request a scan.
            if (statusRequested) {
                statusRequested = false;
                void networkStatus.load(grid.key, iconsEnabled && state.iconPack.available !== false);
            }
            return settings.refresh(grid.accessSources);
        }
    }
    async function refresh({ reloadDetail = false, automatic = false } = {}): Promise<void> {
        if (disposed) return;
        if (state.route.view === 'database' && reloadDetail && !automatic) return database.load();
        // Archive reads are independent of live discovery. A busy server can still serve saved history.
        if (isArchive(state.route) && reloadDetail && !automatic) {
            void archive.load(state.route, true);
            void loadHistory(true);
            void loadTrackingCatalog(true);
            if (state.route.view === 'tracking') void resourceHistory.refresh();
        }
        if (state.route.view === 'server-settings') {
            if (!automatic) await serverSettings.refresh();
            if (disposed) return;
        }
        if (automatic && state.route.view === 'home') {
            clearTimeout(timer);
            await pins.refresh(true);
            schedule();
            return;
        }
        const homeRefresh = state.route.view === 'home' ? pins.refresh() : undefined;
        if (homeRefresh) void homeRefresh.then(schedule);
        if (refreshingGrids) {
            if (isArchive(state.route)) return refreshingGrids;
            if (homeRefresh) {
                await Promise.all([homeRefresh, refreshingGrids]);
                return;
            }
            if (
                !automatic &&
                (['items', 'cpus', 'tracking', 'settings'].includes(state.route.view) || editingOrder())
            ) {
                if (!refreshingAutomatically) return refreshingGrids;
                const route = state.route;
                return refreshingGrids.then(() => {
                    if (!disposed && state.route === route) return refresh({ reloadDetail });
                });
            }
            return reloadDetail ? refreshingGrids.then(() => loadHistory(true)) : refreshingGrids;
        }
        if (state.route.view === 'settings' && reloadDetail && !automatic) statusRequested = true;
        if (!automatic && state.stream) {
            live.stop();
            state.stream = { status: 'connecting', lastEventAt: null };
        }
        clearTimeout(timer);
        discoveryUpdates.clear();
        gridRequest = new AbortController();
        void refreshIconPack();
        refreshingAutomatically = automatic;
        refreshingGrids = (async () => {
            try {
                const grids = await api.grids(gridRequest.signal);
                if (disposed) return;
                // Grid-scoped settings results outrank discovery that was already in flight.
                for (const grid of grids) {
                    const saved = discoveryUpdates.get(grid.key);
                    if (saved) applyGridSettings(grid, saved);
                }
                state.grids = grids;
                restoreSelectedGrid();
                state.gridStatus = 'ready';
                state.gridError = null;
                notify();
                if (isArchive(state.route)) return;
                if (!automatic || (!live.active && !live.reconnecting && !state.refreshing)) await loadItems(automatic);
                else if (!state.grids.some((grid) => grid.key === state.route.gridKey)) invalidateItems();
                else if (state.selected) await resourceHistory.refresh(automatic);
                await loadCrafting();
                await loadCpus(automatic);
                await loadHistory(reloadDetail);
                await loadSettings();
                await loadTrackingCatalog(!automatic);
                await loadStandingOrders(automatic);
                await loadTrackingChart(automatic);
                if (!homeRefresh || state.route.view !== 'home') await pins.refresh(automatic);
            } catch (caught) {
                const error = caught as ApiFailure;
                if (disposed || error.name === 'AbortError') return;
                const status = error.status || 'NETWORK_ERROR';
                if (
                    state.route.view === 'items' &&
                    state.itemStatus === 'ready' &&
                    state.stream?.status === 'connecting' &&
                    isTransientFailure(status)
                ) {
                    if (!live.reconnecting && !state.refreshing) state.itemError = status;
                    notify();
                    return;
                }
                state.gridStatus = 'error';
                state.grids = [];
                state.selectedGridKey = null;
                state.gridError = error.status || 'NETWORK_ERROR';
                if (isArchive(state.route)) return;
                invalidateItems();
                crafting.block(state.gridError);
                cpus.block(state.gridError);
                history.block(state.gridError);
                trackingCatalog.clear(state.gridError);
                trackingRelated.clear(state.gridError);
                statusRequested = false;
                networkStatus.clear();
                settings.block(state.gridError);
                standingOrders.block(state.gridError);
                if (state.route.view !== 'home' || status === 'UNAUTHORIZED') pins.block(state.gridError);
                notify();
            } finally {
                discoveryUpdates.clear();
                refreshingGrids = null;
                refreshingAutomatically = false;
                notify();
                schedule();
            }
        })();
        notify();
        await Promise.all([refreshingGrids, homeRefresh]);
    }
    return {
        state,
        notifications,
        crafting,
        cpus,
        history,
        settings,
        serverSettings,
        pins,
        standingOrders,
        resourceHistory: {
            ...resourceHistory,
            range(millis: number) {
                const route = state.route;
                if (route.view === 'tracking' && route.itemKey !== null && Number.isSafeInteger(millis) && millis > 0) {
                    state.route = { ...route, chartRange: millis };
                    window.history.replaceState(
                        window.history.state,
                        '',
                        trackingHref(route.gridKey, route.itemKey, route.catalog, millis, route.archive, route.until)
                    );
                }
                return resourceHistory.range(millis);
            }
        },
        exportPlan: createPlanExporter(icons),
        icons,
        displayIcons(enabled: boolean) {
            if (iconsEnabled === enabled) return;
            iconsEnabled = enabled;
            state.itemIcons = null;
            cpus.invalidateIcons();
            crafting.invalidateIcons();
            history.invalidateIcons();
            if (state.iconPack.available) trackingCatalog.invalidateIcons();
            resourceHistory.invalidateIcons();
            pins.invalidateIcons();
            standingOrders.invalidateIcons();
            void pins.refresh();
            icons.enabled(enabled && state.iconPack.available === true);
            void loadItems();
            void loadCpus();
            void loadCrafting();
            if (state.route.view === 'history') void loadHistory();
            if (state.iconPack.available) void loadTrackingCatalog(true);
            void loadStandingOrders();
            void resourceHistory.refresh();
            notify();
        },
        subscribe(listener: (state: TerminalState, hint?: TerminalUpdateHint) => void) {
            listeners.add(listener);
            listener(state);
            return () => listeners.delete(listener);
        },
        refresh,
        refreshIconPack,
        route(route: Route) {
            if (!isAdmin && (isArchive(route) || route.view === 'database')) route = { view: 'missing', gridKey: null };
            if (
                route.view === 'plan' &&
                state.route.view === 'plan' &&
                route.gridKey === state.route.gridKey &&
                route.planId === state.route.planId
            ) {
                state.route = route;
                crafting.route(route);
                notify();
                return;
            }
            const related =
                route.gridKey &&
                route.gridKey === state.route.gridKey &&
                isArchive(route) === isArchive(state.route) &&
                ['items', 'tracking'].includes(route.view) &&
                ['items', 'tracking'].includes(state.route.view);
            if (related) {
                live.stop();
                serial++;
                itemRequest?.abort();
                state.refreshing = false;
            } else invalidateItems();
            // Selecting a result changes the detail pane only. Keep the matching page and its snapshot.
            if (
                !related ||
                trackingCatalog.state.status !== 'ready' ||
                catalogAddress(route) !== catalogAddress(state.route)
            )
                trackingCatalog.clear();
            const devices = deviceListAddress(route);
            const chart = route.view === 'tracking' && route.itemKey !== null;
            if (
                !chart &&
                (!devices || trackingRelated.state.status !== 'ready' || devices !== deviceListAddress(state.route))
            )
                trackingRelated.clear();
            if (related && (!chart || state.route.view !== 'tracking')) resourceHistory.clear();
            state.route = route;
            void archive.load(route);
            if (route.view === 'database') void database.load();
            else database.clear();
            pins.route(route);
            const needsDiscovery =
                !!route.gridKey &&
                !isArchive(route) &&
                (state.gridStatus !== 'ready' || !state.grids.some((grid) => grid.key === route.gridKey));
            if (chart && !needsDiscovery) void loadTrackingChart();
            else if (chart) trackingRelated.clear();
            if (route.gridKey && !isArchive(route)) {
                state.selectedGridKey = route.gridKey;
                if (!needsDiscovery) restoreSelectedGrid();
            }
            crafting.route(route);
            cpus.route(route);
            history.route(route);
            networkStatus.clear();
            statusRequested = route.view === 'settings';
            settings.route(route);
            standingOrders.route(route);
            serverSettings.route(route);
            notify();
            if (needsDiscovery) void refresh();
            else {
                void loadItems();
                loadCrafting();
                loadCpus();
                loadHistory();
                void loadTrackingCatalog();
                loadSettings();
                loadStandingOrders();
            }
            void pins.refresh();
            schedule();
        },
        search(value: string) {
            state.search = value;
            notify();
        },
        select(item: StoredResource | null, historyRangeMillis?: number) {
            state.selected = item;
            selectedHistoryRange = item ? historyRangeMillis : undefined;
            void resourceHistory.select(state.route.gridKey, item?.itemKey ?? null, selectedHistoryRange);
            notify();
        },
        preference<K extends keyof Preferences>(name: K, value: Preferences[K]) {
            preferences.set(name, value);
            if (name === 'autoRefresh') {
                if (value) {
                    if (state.route.view === 'items') void loadItems();
                    void loadCpus();
                } else {
                    if (!liveItems()) live.stop();
                    cpus.stopLive();
                }
                schedule();
            }
            notify();
        },
        dispose() {
            disposed = true;
            live.stop();
            notifications.dispose();
            clearTimeout(timer);
            gridRequest?.abort();
            itemRequest?.abort();
            iconRequest?.abort();
            crafting.dispose();
            cpus.dispose();
            history.dispose();
            trackingCatalog.clear();
            trackingRelated.clear();
            archive.clear();
            database.clear();
            resourceHistory.dispose();
            settings.dispose();
            networkStatus.clear();
            serverSettings.dispose();
            pins.dispose();
            standingOrders.dispose();
            icons.dispose();
            listeners.clear();
        }
    };
}
