import type { Api, ApiFailure } from './api.js';
import type { DatabaseStatistics } from './api-types.js';

export type DatabaseState = {
    loading: boolean;
    data: DatabaseStatistics | null;
    error: string | null;
};

export function createDatabase(api: Api, changed: () => void) {
    const state: DatabaseState = { loading: false, data: null, error: null };
    let request: AbortController | undefined;

    function clear() {
        request?.abort();
        request = undefined;
        state.loading = false;
        state.data = null;
        state.error = null;
    }

    async function load() {
        if (request) return;
        const current = (request = new AbortController());
        state.loading = true;
        state.error = null;
        changed();
        try {
            const data = await api.database(current.signal);
            if (!current.signal.aborted) state.data = data;
        } catch (error) {
            if (current.signal.aborted) return;
            state.data = null;
            state.error = (error as ApiFailure).status || 'NETWORK_ERROR';
        } finally {
            if (current === request) {
                request = undefined;
                state.loading = false;
                changed();
            }
        }
    }

    return { state, load, clear };
}
