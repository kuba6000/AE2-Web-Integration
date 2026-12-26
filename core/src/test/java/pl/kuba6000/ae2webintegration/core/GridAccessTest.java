package pl.kuba6000.ae2webintegration.core;

import static org.junit.jupiter.api.Assertions.*;
import static pl.kuba6000.ae2webintegration.core.CoreEngine.GRID_IDENTITIES;
import static pl.kuba6000.ae2webintegration.core.TestGridFixtures.OWNER_ID;
import static pl.kuba6000.ae2webintegration.core.api.AEApi.AEControllerState.CONTROLLER_CONFLICT;

import java.io.IOException;
import java.util.List;

import org.junit.jupiter.api.Test;

import pl.kuba6000.ae2webintegration.core.grid.GridAccess;
import pl.kuba6000.ae2webintegration.core.identity.StableKey;

@SuppressWarnings("PMD.AvoidMagicNumbers")
class GridAccessTest extends GridTestScope {

    @Test
    void currentSourcesGrantOnlyTheirPlayersAndAdminBypassesSources() throws Exception {
        TestGridFixtures.TestGrid grid = TestGridFixtures.grid(1, 42);
        GridAccess.View view = GridAccess.list(TestGridFixtures.ae(grid))
            .get(0);
        assertTrue(view.allows(TestGridFixtures.principal(42)));
        assertTrue(view.allows(TestGridFixtures.principal(OWNER_ID)));
        assertFalse(view.allows(TestGridFixtures.principal(99)));
        grid.withoutSources();
        assertFalse(view.allows(TestGridFixtures.principal(42)));
        assertTrue(view.allows(WebPrincipal.admin()));
        assertTrue(view.allows(WebPrincipal.localhost()));
        assertFalse(GridAccess.allows(null, WebPrincipal.admin()));
    }

    @Test
    void listingRequiresValidatedUsableIdentity() throws Exception {
        TestGridFixtures.TestGrid online = TestGridFixtures.grid(1);
        TestGridFixtures.TestGrid booting = TestGridFixtures.grid(2)
            .booting();
        TestGridFixtures.TestGrid conflicted = TestGridFixtures.grid(3)
            .controllerState(CONTROLLER_CONFLICT);
        TestGridFixtures.TestGrid noController = TestGridFixtures.grid(4)
            .noController();
        TestGridFixtures.TestGrid noPathing = TestGridFixtures.grid(5)
            .withoutPathingGrid();
        List<GridAccess.View> views = GridAccess
            .list(TestGridFixtures.ae(online, booting, conflicted, noController, noPathing));
        assertEquals(1, views.size());
        assertSame(
            online,
            views.get(0)
                .grid());
    }

    @Test
    void keyedLookupResolvesAValidatedGridAndExcludesItWhileBooting() throws Exception {
        TestGridFixtures.TestGrid grid = TestGridFixtures.grid(1, 42);
        StableKey key = CoreEngine.GRID_IDENTITIES.getKey(grid);
        assertNotNull(key);
        GridAccess.View view = GridAccess.find(key);
        assertNotNull(view);
        assertSame(grid, view.grid());
        assertEquals(key, view.key());
        assertTrue(view.allows(TestGridFixtures.principal(42)));
        grid.booting();
        assertEquals(key, GRID_IDENTITIES.getKey(grid));
        assertNull(GridAccess.find(key));
    }

    @Test
    void keyedLookupExcludesUnusableControllerStatesAndMissingPathing() throws Exception {
        TestGridFixtures.TestGrid conflicted = TestGridFixtures.grid(1);
        TestGridFixtures.TestGrid noController = TestGridFixtures.grid(2);
        TestGridFixtures.TestGrid noPathing = TestGridFixtures.grid(3);
        StableKey conflictedKey = CoreEngine.GRID_IDENTITIES.getKey(conflicted);
        StableKey noControllerKey = CoreEngine.GRID_IDENTITIES.getKey(noController);
        StableKey noPathingKey = CoreEngine.GRID_IDENTITIES.getKey(noPathing);
        assertNotNull(conflictedKey);
        assertNotNull(noControllerKey);
        assertNotNull(noPathingKey);
        conflicted.controllerState(CONTROLLER_CONFLICT);
        noController.noController();
        noPathing.withoutPathingGrid();
        assertNull(GridAccess.find(conflictedKey));
        assertNull(GridAccess.find(noControllerKey));
        assertNull(GridAccess.find(noPathingKey));
    }

    @Test
    void keyedLookupExcludesMissingAndRetiredIdentities() throws Exception {
        assertNull(GridAccess.find(TestGridFixtures.key(99)));
        TestGridFixtures.TestGrid grid = TestGridFixtures.grid(1);
        StableKey key = CoreEngine.GRID_IDENTITIES.getKey(grid);
        assertNotNull(key);
        CoreEngine.GRID_IDENTITIES.controllerRemoved(grid.position());
        assertNull(GridAccess.find(key));
    }

    @Test
    void keyedLookupRequiresAnInitializedSave() {
        CoreEngine.GRID_IDENTITIES.clear();
        assertThrows(IOException.class, () -> GridAccess.find(TestGridFixtures.key(1)));
    }

    @Test
    void reverseBindingFollowsRebuiltGridAndRetiresWithLastController() {
        TestGridFixtures.TestGrid oldGrid = TestGridFixtures.grid(1);
        StableKey key = GRID_IDENTITIES.getKey(oldGrid);
        assertNotNull(key);
        TestGridFixtures.TestGrid replacement = TestGridFixtures.grid(1);
        assertSame(replacement, GRID_IDENTITIES.getGrid(key));
        assertNull(GRID_IDENTITIES.getKey(oldGrid));
        GRID_IDENTITIES.controllerRemoved(replacement.position());
        assertNull(GRID_IDENTITIES.getGrid(key));
    }

    @Test
    void retainedSettingsDoNotAuthorizeBeforeGridIsLoadedAgain() throws Exception {
        TestGridFixtures.TestGrid grid = TestGridFixtures.grid(1);
        StableKey key = GRID_IDENTITIES.getKey(grid);
        assertNotNull(key);
        TestGridFixtures.setTracked(GRID_IDENTITIES, key, true);
        worlds.initialize(gridSave);
        assertTrue(TestGridFixtures.isTracked(GRID_IDENTITIES, key));
        assertNull(GRID_IDENTITIES.getGrid(key));
        GRID_IDENTITIES.controllerValidated(grid);
        assertSame(grid, GRID_IDENTITIES.getGrid(key));
    }
}
