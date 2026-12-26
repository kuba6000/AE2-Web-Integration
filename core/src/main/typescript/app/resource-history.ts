import type { ResourceHistoryPoint, IconMetadata } from './api-types.js';
import type { Api, ApiFailure } from './api.js';

export type ResourceHistoryState = {
    rangeMillis: number;
    from: number;
    until: number;
    status: 'idle' | 'loading' | 'ready' | 'error';
    points: ResourceHistoryPoint[];
    baseline: ResourceHistoryPoint | null;
    icons: IconMetadata | null;
    enabled: boolean;
    complete: boolean;
    truncated: boolean;
    error: string | null;
};

/** Selection-scoped history reads share the application refresh lifecycle; themes only render data. */
export function createResourceHistory(
    api: Pick<Api, 'resourceHistory'>,
    changed: () => void,
    iconsEnabled: () => boolean,
    onWindow?: (range: number, until: number) => void
) {
    const state: ResourceHistoryState = {
        rangeMillis: 900000,
        from: 0,
        until: 0,
        status: 'idle',
        points: [],
        baseline: null,
        icons: null,
        enabled: false,
        complete: true,
        truncated: false,
        error: null
    };
    let preferredRangeMillis = state.rangeMillis;
    let selected: { gridKey: string; itemKey: string; until: number | null; archive: boolean } | null = null;
    let request: AbortController | undefined;
    let generation = 0;
    let reading = false;
    async function refresh(automatic = false) {
        if (!selected || reading) return;
        if (automatic && state.status === 'ready' && (selected.until !== null || Date.now() - state.until < 30000))
            return;
        const current = selected;
        const version = generation;
        request = new AbortController();
        reading = true;
        if (state.status !== 'ready') state.status = 'loading';
        changed();
        try {
            const until = current.until ?? Date.now();
            const from = Math.max(0, until - state.rangeMillis);
            onWindow?.(state.rangeMillis, until);
            const history = await api.resourceHistory(
                current.gridKey,
                current.itemKey,
                request.signal,
                from,
                iconsEnabled(),
                until,
                current.archive
            );
            if (version !== generation) return;
            Object.assign(state, history.data, { icons: history.icons, status: 'ready', error: null, from, until });
        } catch (caught) {
            const error = caught as ApiFailure;
            if (version !== generation || error.name === 'AbortError') return;
            Object.assign(state, {
                status: 'error',
                points: [],
                baseline: null,
                icons: null,
                error: error.status || 'NETWORK_ERROR'
            });
        } finally {
            if (version === generation) {
                reading = false;
                changed();
            }
        }
    }
    function clear() {
        generation++;
        request?.abort();
        reading = false;
        selected = null;
        Object.assign(state, {
            status: 'idle',
            points: [],
            baseline: null,
            icons: null,
            enabled: false,
            complete: true,
            truncated: false,
            error: null
        });
    }
    return {
        state,
        invalidateIcons() {
            state.icons = null;
            generation++;
            request?.abort();
            reading = false;
        },
        async select(
            gridKey: string | null,
            itemKey: string | null,
            rangeMillis?: number,
            until: number | null = null,
            archive = false
        ) {
            clear();
            state.rangeMillis =
                rangeMillis !== undefined && Number.isSafeInteger(rangeMillis) && rangeMillis > 0
                    ? rangeMillis
                    : preferredRangeMillis;
            if (gridKey && itemKey) {
                selected = { gridKey, itemKey, until, archive };
                await refresh();
            } else changed();
        },
        refresh,
        async range(millis: number) {
            if (!Number.isSafeInteger(millis) || millis <= 0) return;
            preferredRangeMillis = millis;
            if (state.rangeMillis === millis && !selected?.until) return;
            const current = selected;
            clear();
            state.rangeMillis = millis;
            selected = current?.archive ? current : current ? { ...current, until: null } : null;
            await refresh();
        },
        clear,
        dispose: clear
    };
}
