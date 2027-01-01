package pl.kuba6000.ae2webintegration.core.http.endpoint.tracking;

import java.io.IOException;
import java.io.UncheckedIOException;

import pl.kuba6000.ae2webintegration.core.CoreEngine;
import pl.kuba6000.ae2webintegration.core.ae2request.async.IAsyncRequest;
import pl.kuba6000.ae2webintegration.core.http.ApiStatus;
import pl.kuba6000.ae2webintegration.core.http.contract.QueryParam;
import pl.kuba6000.ae2webintegration.core.persistence.GridArchive;

abstract class HistoryRequest extends IAsyncRequest {

    /**
     * Read a persisted network, including offline or deleted networks. Requires administrator or trusted localhost
     * access.
     */
    @QueryParam("archive")
    boolean archive;

    @Override
    protected final boolean authorizeGrid() {
        if (!archive) return super.authorizeGrid();
        if (!context.isAdmin()) {
            deny(ApiStatus.NO_PERMISSIONS);
            return false;
        }
        GridArchive store = CoreEngine.getGridArchive();
        try {
            if (store == null) deny(ApiStatus.SERVER_STOPPING);
            else if (!store.contains(gridKey)) deny(ApiStatus.GRID_NOT_FOUND);
            else return true;
            return false;
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }
}
