import type { Api, ApiFailure } from './api.js';
import type {
    ActivityTotals,
    AddonType,
    HistoricalResource,
    IconMetadata,
    StockObservation,
    TrackingDevice,
    Unattributed
} from './api-types.js';
import type { Route } from './router.js';

export type TrackingCatalogState = {
    status: 'idle' | 'loading' | 'ready' | 'error';
    resources: HistoricalResource[];
    addonTypes: AddonType[];
    devices: TrackingDevice[];
    icons: IconMetadata | null;
    activity: Record<string, ActivityTotals>;
    stock: Record<string, StockObservation>;
    windowEnd: number | null;
    refreshedAt: number | null;
    unattributed: Unattributed | null;
    hasDeviceHistory?: boolean;
    lastObservedAt: Record<string, number>;
    nextAfter: string | null;
    error: string | null;
};

export function createTrackingCatalog(
    api: Pick<Api, 'historicalResources' | 'trackingDevices'>,
    changed: () => void,
    showIcons: () => boolean
) {
    const empty = (error: string | null = null): TrackingCatalogState => ({
        status: error ? 'error' : 'idle',
        resources: [],
        addonTypes: [],
        devices: [],
        icons: null,
        activity: {},
        stock: {},
        windowEnd: null,
        refreshedAt: null,
        unattributed: null,
        hasDeviceHistory: undefined,
        lastObservedAt: {},
        nextAfter: null,
        error
    });
    const state = empty();
    let request: AbortController | undefined;
    let pendingEnd: number | null = null;
    function clear(error: string | null = null) {
        request?.abort();
        request = undefined;
        Object.assign(state, empty(error));
    }
    return {
        state,
        clear,
        invalidateIcons() {
            request?.abort();
            request = undefined;
            state.icons = null;
        },
        async load(route: Extract<Route, { itemKey: null }>, manual: boolean, onStale?: () => void) {
            if (request && pendingEnd === route.until) return;
            if (!manual && (request || state.status === 'ready')) return;
            // A new chart window can arrive while the previous device breakdown is still in flight.
            request?.abort();
            pendingEnd = route.until;
            const current = (request = new AbortController());
            if (state.status !== 'ready') state.status = 'loading';
            state.error = null;
            changed();
            try {
                if (route.devices) {
                    const page = await api.trackingDevices(route.gridKey, route, current.signal);
                    if (!current.signal.aborted)
                        Object.assign(state, {
                            status: 'ready',
                            devices: page.data,
                            refreshedAt: Date.now(),
                            unattributed: page.unattributed ?? null,
                            hasDeviceHistory: page.hasDeviceHistory,
                            windowEnd: page.windowEnd ?? null,
                            nextAfter: page.nextAfter ?? null
                        });
                    return;
                }
                const page = await api.historicalResources(route.gridKey, route, current.signal, showIcons());
                if (!current.signal.aborted)
                    Object.assign(state, {
                        status: 'ready',
                        resources: page.data,
                        addonTypes: page.addonTypes ?? [],
                        refreshedAt: Date.now(),
                        icons: page.icons,
                        activity: page.activity ?? {},
                        stock: page.stock ?? {},
                        windowEnd: page.windowEnd ?? null,
                        lastObservedAt: page.lastObservedAt ?? {},
                        nextAfter: page.nextAfter ?? null
                    });
            } catch (caught) {
                if (current.signal.aborted) return;
                const status = (caught as ApiFailure).status || 'NETWORK_ERROR';
                clear(status);
                if (status === 'STALE_CURSOR' && route.after) onStale?.();
            } finally {
                if (request === current) request = undefined;
                changed();
            }
        }
    };
}
