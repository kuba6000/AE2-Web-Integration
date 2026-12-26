import type { Api, ApiFailure } from './api.js';
import type { ArchiveLimits, ArchivedGrid } from './api-types.js';
import { archiveHref, isArchive, type Route } from './router.js';

export type ArchiveState = {
    status: 'idle' | 'loading' | 'ready' | 'error';
    rows: ArchivedGrid[];
    limits: ArchiveLimits | null;
    nextAfter: string | null;
    returnHref: string;
    error: string | null;
};

/** The index and its detail header share one page. Opening a listed network needs no second lookup. */
export function createArchive(api: Api, changed: () => void) {
    const state: ArchiveState = {
        status: 'idle',
        rows: [],
        limits: null,
        nextAfter: null,
        returnHref: archiveHref(),
        error: null
    };
    let request: AbortController | undefined;
    function clear() {
        request?.abort();
        request = undefined;
        state.rows = [];
        state.limits = null;
        state.nextAfter = null;
        state.status = 'idle';
        state.error = null;
    }
    async function load(route: Route, force = false) {
        if (!isArchive(route)) {
            clear();
            state.returnHref = archiveHref();
            return;
        }

        if (route.view === 'archive') state.returnHref = archiveHref(route.search, route.after);
        else if (!force && state.rows.some((row) => row.key === route.gridKey)) return;
        clear();
        const current = (request = new AbortController());
        state.status = 'loading';
        changed();
        try {
            const page = await api.archive(
                route.view === 'archive' ? { search: route.search, after: route.after } : { key: route.gridKey! },
                current.signal
            );
            if (current.signal.aborted) return;
            state.rows = page.data;
            state.limits = page.limits ?? null;
            state.nextAfter = page.nextAfter ?? null;
            state.status = 'ready';
        } catch (error) {
            if (current.signal.aborted) return;
            state.status = 'error';
            state.error = (error as ApiFailure).status || 'NETWORK_ERROR';
        } finally {
            if (request === current) {
                request = undefined;
                changed();
            }
        }
    }
    return { state, load, clear };
}
