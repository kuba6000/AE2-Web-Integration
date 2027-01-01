import type { Api, ApiFailure } from './api.js';
import type { IconMetadata, NetworkStatus } from './api-types.js';

export type NetworkStatusState = {
    data: NetworkStatus | null;
    icons: IconMetadata | null;
    loading: boolean;
    error: string | null;
};

export function createNetworkStatus(api: Api, changed: () => void) {
    const state: NetworkStatusState = { data: null, icons: null, loading: false, error: null };
    let request: AbortController | null = null;
    return {
        state,
        clear() {
            request?.abort();
            request = null;
            Object.assign(state, { data: null, icons: null, loading: false, error: null });
        },
        async load(key: string, icons: boolean) {
            if (state.loading) return;
            const current = new AbortController();
            request = current;
            state.loading = true;
            state.error = null;
            changed();
            try {
                const result = await api.networkStatus(key, current.signal, icons);
                if (current.signal.aborted) return;
                state.data = result.data;
                state.icons = result.icons;
            } catch (caught) {
                if (current.signal.aborted) return;
                state.data = null;
                state.icons = null;
                state.error = (caught as ApiFailure).status || 'NETWORK_ERROR';
            }
            request = null;
            state.loading = false;
            changed();
        }
    };
}
