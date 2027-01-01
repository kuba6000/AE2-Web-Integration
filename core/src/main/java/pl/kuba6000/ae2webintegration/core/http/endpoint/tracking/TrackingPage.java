package pl.kuba6000.ae2webintegration.core.http.endpoint.tracking;

import java.util.concurrent.TimeUnit;

import org.jetbrains.annotations.Nullable;

import pl.kuba6000.ae2webintegration.core.tracking.storage.IStorageHistoryStore;

final class TrackingPage {

    static final int DEFAULT_LIMIT = 50;
    static final int HOUR = 60;
    private static final int MAX_SEARCH = 256;
    private static final int QUARTER_HOUR = 15;
    private static final int DAY = 1440;

    private TrackingPage() {}

    static @Nullable Long positiveId(@Nullable String after) {
        if (after == null) return null;
        long parsed = Long.parseLong(after);
        if (parsed < 1 || !Long.toString(parsed)
            .equals(after)) throw new IllegalArgumentException("Invalid cursor");
        return parsed;
    }

    static void validate(int limit, @Nullable String search) {
        if (limit < 1 || limit > IStorageHistoryStore.MAX_PAGE_SIZE || search != null && search.length() > MAX_SEARCH)
            throw new IllegalArgumentException("Invalid page size or search");
    }

    static long windowStart(int limit, @Nullable String search, int minutes, long until) {
        validate(limit, search);
        if (until < 0 || minutes != QUARTER_HOUR && minutes != HOUR && minutes != DAY)
            throw new IllegalArgumentException("Invalid activity window");
        return until - TimeUnit.MINUTES.toMillis(minutes);
    }
}
