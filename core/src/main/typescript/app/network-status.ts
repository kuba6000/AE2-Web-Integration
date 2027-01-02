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
    let packId: string | null | undefined;
    return {
        state,
        setIconPack(id: string | null) {
            packId = id;
            if (state.icons?.packId !== id) state.icons = null;
        },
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
                // Pack discovery and the snapshot can finish in either order. Never rescan for updated icons.
                state.icons = packId === undefined || result.icons?.packId === packId ? result.icons : null;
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
