import type { HistoricalResource } from './api-types.js';

const catalogSorts = ['INPUT', 'OUTPUT', 'STOCK', 'INSERTS', 'EXTRACTS', 'RECENT', 'NAME', 'NAME_DESC'] as const;
const deviceSorts = ['OPERATIONS', 'INSERTS', 'EXTRACTS'] as const;

export function isDeviceSort(value: string) {
    return deviceSorts.some((sort) => sort === value);
}

const catalogTypes = ['ITEM', 'FLUID', 'OTHER'] as const satisfies readonly HistoricalResource['resourceType'][];

export type TrackingCatalogLocation = {
    archive?: boolean;
    search: string;
    after: string | null;
    type: HistoricalResource['resourceType'] | null;
    sort: (typeof catalogSorts)[number] | (typeof deviceSorts)[number];
    devices: boolean;
    resourceKey: string | null;
    deviceId: string | null;
    scopeLabel: string | null;
    back: string | null;
    minutes: 15 | 60 | 1440;
    until: number | null;
};

export function catalogSortRequiresType(sort: TrackingCatalogLocation['sort']) {
    return sort === 'INPUT' || sort === 'OUTPUT' || sort === 'STOCK';
}

function readCatalog(params: URLSearchParams, archive = false): TrackingCatalogLocation {
    const requestedType = params.get('type');
    const requestedSort = params.get('sort');
    const devices = params.get('devices') === '1';
    const id = params.get('deviceId');
    const deviceId = !devices && id && /^[1-9]\d*$/.test(id) ? id : null;
    const sort = devices
        ? (deviceSorts.find((value) => value === requestedSort) ?? 'OPERATIONS')
        : (catalogSorts.find((value) => value === requestedSort && !(deviceId && value === 'STOCK')) ??
          (deviceId || archive ? 'NAME' : 'INPUT'));
    const defaultType = catalogSortRequiresType(sort) ? 'ITEM' : null;
    const minutes = params.get('minutes');
    const until = Number(params.get('until'));
    return {
        ...(archive ? { archive } : {}),
        devices,
        deviceId,
        resourceKey: devices ? params.get('itemKey') : null,
        scopeLabel: params.get('scopeLabel'),
        back: params.get('back'),
        search: params.get('search') ?? '',
        after: params.get('after'),
        type: devices ? null : (catalogTypes.find((value) => value === requestedType) ?? defaultType),
        sort,
        minutes: minutes === '15' ? 15 : minutes === '1440' ? 1440 : 60,
        until: Number.isSafeInteger(until) && until > 0 && until <= 8640000000000000 ? until : null
    };
}

export function trackingCatalogParams(options: Partial<TrackingCatalogLocation>) {
    const params = new URLSearchParams();
    if (options.devices && options.resourceKey) params.set('itemKey', options.resourceKey);
    if (options.deviceId) params.set('deviceId', options.deviceId);
    if (options.search) params.set('search', options.search);
    if (options.type) params.set('type', options.type);
    if (options.sort) params.set('sort', options.sort);
    if (options.minutes && options.minutes !== 60) params.set('minutes', String(options.minutes));
    if (options.until) params.set('until', String(options.until));
    if (options.after) params.set('after', options.after);
    return params;
}

export function archiveHref(search = '', after: string | null = null) {
    const params = new URLSearchParams();
    if (search) params.set('search', search);
    if (after) params.set('after', after);
    return '#/archive' + (params.size ? '?' + params : '');
}

export type Route =
    | { view: 'archive'; gridKey: null; search: string; after: string | null }
    | { view: 'home' | 'missing' | 'web-settings' | 'server-settings' | 'about'; gridKey: null }
    | { view: 'items' | 'settings'; gridKey: string }
    | {
          view: 'tracking';
          gridKey: string;
          archive?: boolean;
          itemKey: string;
          catalog?: TrackingCatalogLocation;
          chartRange?: number;
      }
    | ({ view: 'tracking'; gridKey: string; itemKey: null } & TrackingCatalogLocation)
    | { view: 'cpus'; gridKey: string; cpuKey: string | null }
    | { view: 'history'; gridKey: string; archive?: boolean; entryId: string | null }
    | { view: 'plan'; gridKey: string; planId: string; tree?: boolean }
    | { view: 'standing-orders'; gridKey: string; editor: StandingOrderEditorRoute | null };
/** `order` is null for a new standing order, whose `itemKey` optionally prefills its resource. */
export type StandingOrderEditorRoute = { order: string | null; itemKey: string | null };

export function isArchive(route: Route) {
    return route.view === 'archive' || ((route.view === 'history' || route.view === 'tracking') && !!route.archive);
}

export function readRoute(): Route {
    const hash = location.hash.replace(/^#/, '');
    if (hash === '/archive' || hash.startsWith('/archive?')) {
        const params = new URLSearchParams(hash.slice('/archive'.length));
        return { view: 'archive', gridKey: null, search: params.get('search') ?? '', after: params.get('after') };
    }
    const archive = hash.startsWith('/archive/');
    const historyPath = archive ? '/grids/' + hash.slice('/archive/'.length) : hash;
    const scope = archive ? { archive } : {};
    if (!hash || hash === '/' || hash === '/home') return { view: 'home', gridKey: null };
    if (hash === '/web-settings') return { view: 'web-settings', gridKey: null };
    if (hash === '/server-settings') return { view: 'server-settings', gridKey: null };
    if (hash === '/about') return { view: 'about', gridKey: null };
    const catalog = /^\/grids\/([^/]+)\/tracking(?:\?([^#]*))?$/.exec(historyPath);
    if (catalog) {
        try {
            const params = new URLSearchParams(catalog[2]);
            return {
                view: 'tracking',
                ...scope,
                gridKey: decodeURIComponent(catalog[1]),
                itemKey: null,
                ...readCatalog(params, archive)
            };
        } catch {
            return { view: 'missing', gridKey: null };
        }
    }
    const tracking = /^\/grids\/([^/]+)\/tracking\/([^/?]+)(?:\?([^#]*))?$/.exec(historyPath);
    if (tracking) {
        try {
            const params = new URLSearchParams(tracking[3]);
            const chartRange = Number(params.get('chartRange'));
            return {
                view: 'tracking',
                ...scope,
                gridKey: decodeURIComponent(tracking[1]),
                itemKey: decodeURIComponent(tracking[2]),
                ...([900000, 3600000, 86400000, 604800000, 1296000000].includes(chartRange) ? { chartRange } : {}),
                ...(params.has('catalog') ? { catalog: readCatalog(params, archive) } : {})
            };
        } catch {
            return { view: 'missing', gridKey: null };
        }
    }
    const settings = /^\/grids\/([^/]+)\/settings$/.exec(hash);
    if (settings) {
        try {
            return { view: 'settings', gridKey: decodeURIComponent(settings[1]) };
        } catch {
            // Malformed URL encoding falls through to the missing-route view.
        }
    }
    const history = /^\/grids\/([^/]+)\/history(?:\/(\d+))?$/.exec(historyPath);
    if (history) {
        try {
            return { view: 'history', ...scope, gridKey: decodeURIComponent(history[1]), entryId: history[2] ?? null };
        } catch {
            // Malformed URL encoding falls through to the missing-route view.
        }
    }
    const cpu = /^\/grids\/([^/]+)\/cpus(?:\/([^/]+))?$/.exec(hash);
    if (cpu) {
        try {
            return {
                view: 'cpus',
                gridKey: decodeURIComponent(cpu[1]),
                cpuKey: cpu[2] ? decodeURIComponent(cpu[2]) : null
            };
        } catch {
            // Malformed URL encoding falls through to the missing-route view.
        }
    }
    const plan = /^\/grids\/([^/]+)\/plans\/([1-9]\d*)(\/tree)?$/.exec(hash);
    if (plan) {
        try {
            return {
                view: 'plan',
                gridKey: decodeURIComponent(plan[1]),
                planId: plan[2],
                ...(plan[3] ? { tree: true } : {})
            };
        } catch {
            // Malformed URL encoding falls through to the missing-route view.
        }
    }
    const orders = /^\/grids\/([^/]+)\/standing-orders(?:\/(new)(?:\/([^/]+))?|\/([^/]+))?$/.exec(hash);
    if (orders) {
        try {
            const editor: StandingOrderEditorRoute | null = orders[2]
                ? { order: null, itemKey: orders[3] ? decodeURIComponent(orders[3]) : null }
                : orders[4]
                  ? { order: decodeURIComponent(orders[4]), itemKey: null }
                  : null;
            return { view: 'standing-orders', gridKey: decodeURIComponent(orders[1]), editor };
        } catch {
            // Malformed URL encoding falls through to the missing-route view.
        }
    }
    const match = /^\/grids\/([^/]+)\/items$/.exec(hash);
    if (match) {
        try {
            return { view: 'items', gridKey: decodeURIComponent(match[1]) };
        } catch {
            // Malformed URL encoding falls through to the missing-route view.
        }
    }
    return { view: 'missing', gridKey: null };
}

export function navigateToPlan(gridKey: string, planId: string | number, tree = false) {
    location.hash = `/grids/${encodeURIComponent(gridKey)}/plans/${planId}${tree ? '/tree' : ''}`;
}

export function cpuHref(gridKey: string | null, cpuKey: string | null = null) {
    return `#/grids/${encodeURIComponent(String(gridKey))}/cpus${cpuKey ? '/' + encodeURIComponent(cpuKey) : ''}`;
}

export function historyHref(gridKey: string | null, entryId: string | number | null = null, archive = false) {
    return `#/${archive ? 'archive' : 'grids'}/${encodeURIComponent(String(gridKey))}/history${entryId === null ? '' : '/' + entryId}`;
}

export function navigateToGrid(key: string | null) {
    location.hash = key ? `/grids/${encodeURIComponent(key)}/items` : '/';
}

function catalogRouteParams(options: Partial<TrackingCatalogLocation>) {
    const params = trackingCatalogParams(options);
    if (options.devices) params.set('devices', '1');
    if (options.scopeLabel) params.set('scopeLabel', options.scopeLabel);
    if (options.back) {
        // Repeated chart → initiators → resources visits can nest older return links.
        let back = options.back;
        if (back.length > 4096 && back.includes('?')) {
            const [path, query] = back.split('?', 2);
            const parent = new URLSearchParams(query);
            parent.delete('back');
            back = path + '?' + parent;
        }
        params.set('back', back);
    }
    return params;
}

export function trackingMinutes(range: number) {
    return range === 900000 ? 15 : range === 3600000 ? 60 : 1440;
}

export function resourceDevices(
    gridKey: string,
    itemKey: string,
    range: number,
    until: number,
    archive?: boolean
): Extract<Route, { itemKey: null }> {
    const minutes = trackingMinutes(range);
    return {
        view: 'tracking',
        gridKey,
        itemKey: null,
        ...readCatalog(new URLSearchParams('devices=1'), archive),
        resourceKey: itemKey,
        minutes,
        until
    };
}

export function parentDevices(route: Extract<Route, { itemKey: null }>): TrackingCatalogLocation {
    const root = trackingCatalogHref(route.gridKey, { archive: route.archive });
    const back = route.back;
    if (back?.startsWith(root + '?')) {
        const parent = readCatalog(new URLSearchParams(back.slice(root.length + 1)), route.archive);
        if (parent.devices) return { ...parent, minutes: route.minutes, until: route.until ?? parent.until };
    }
    return {
        ...readCatalog(new URLSearchParams('devices=1'), route.archive),
        minutes: route.minutes,
        until: route.until,
        back: back?.startsWith(root + '/') ? back : null
    };
}

export function trackingCatalogHref(gridKey: string, options: Partial<TrackingCatalogLocation> = {}) {
    const params = catalogRouteParams(options);
    return `#/${options.archive ? 'archive' : 'grids'}/${encodeURIComponent(gridKey)}/tracking${params.size ? '?' + params : ''}`;
}

export function trackingHref(
    gridKey: string,
    itemKey: string,
    catalog?: TrackingCatalogLocation,
    chartRange?: number,
    archive = catalog?.archive
) {
    const href = `#/${archive ? 'archive' : 'grids'}/${encodeURIComponent(gridKey)}/tracking/${encodeURIComponent(itemKey)}`;
    if (!catalog && !chartRange) return href;
    const params = catalogRouteParams(catalog ?? {});
    if (catalog) params.set('catalog', '1');
    if (chartRange) params.set('chartRange', String(chartRange));
    return href + '?' + params;
}

export function standingOrdersHref(gridKey: string | null, editor: StandingOrderEditorRoute | null = null) {
    const base = `#/grids/${encodeURIComponent(String(gridKey))}/standing-orders`;
    if (!editor) return base;
    if (editor.order !== null) return `${base}/${encodeURIComponent(editor.order)}`;
    return `${base}/new${editor.itemKey === null ? '' : '/' + encodeURIComponent(editor.itemKey)}`;
}
