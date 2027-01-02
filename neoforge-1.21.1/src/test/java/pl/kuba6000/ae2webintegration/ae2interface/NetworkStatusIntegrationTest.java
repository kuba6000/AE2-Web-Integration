package pl.kuba6000.ae2webintegration.ae2interface;

import static appeng.menu.me.networktool.NetworkStatus.fromGrid;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import java.util.Collections;
import java.util.List;

import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.item.Items;
import net.neoforged.neoforge.server.ServerLifecycleHooks;

import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import appeng.api.networking.IGridNode;
import appeng.api.networking.energy.IEnergyService;
import appeng.api.networking.pathing.ChannelMode;
import appeng.api.stacks.AEItemKey;
import appeng.me.Grid;
import appeng.me.service.PathingService;
import appeng.menu.me.networktool.MachineGroup;
import pl.kuba6000.ae2webintegration.core.grid.NetworkStatus;
import pl.kuba6000.ae2webintegration.core.interfaces.IAEGrid;

class NetworkStatusIntegrationTest {

    @Test
    void transformedGridMatchesNetworkToolAndHonorsPerGridChannelMode() {
        Grid grid = mock(Grid.class);
        IAEGrid web = (IAEGrid) grid;
        when(web.web$getNetworkStatus()).thenCallRealMethod();
        PathingService pathing = mock(PathingService.class);
        when(grid.getPathingService()).thenReturn(pathing);
        when(pathing.getChannelMode()).thenReturn(ChannelMode.X2);
        when(pathing.getUsedChannels()).thenReturn(2);
        IEnergyService energy = mock(IEnergyService.class);
        when(grid.getEnergyService()).thenReturn(energy);
        when(energy.getStoredPower()).thenReturn(52.5);
        when(energy.getMaxStoredPower()).thenReturn(100.0);
        when(energy.getAvgPowerInjection()).thenReturn(2.5);
        when(energy.getAvgPowerUsage()).thenReturn(3.75);
        List<IGridNode> nodes = List.of(machine(true, 1.5), machine(false, 2), machine(true, 3), mock(IGridNode.class));
        when(grid.getNodes()).thenReturn(nodes);
        when(grid.getMachineClasses()).thenReturn(List.of(Object.class));
        when(grid.getMachineNodes(Object.class)).thenReturn(nodes);

        appeng.menu.me.networktool.NetworkStatus tool = fromGrid(grid);
        MinecraftServer server = mock(MinecraftServer.class);
        when(server.registryAccess()).thenReturn(RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY));
        NetworkStatus status;
        NetworkStatus unlimited;
        try (MockedStatic<ServerLifecycleHooks> lifecycle = mockStatic(ServerLifecycleHooks.class)) {
            lifecycle.when(ServerLifecycleHooks::getCurrentServer)
                .thenReturn(server);
            status = web.web$getNetworkStatus();
            when(pathing.getChannelMode()).thenReturn(ChannelMode.INFINITE);
            unlimited = web.web$getNetworkStatus();
        }
        assertEquals(4, status.nodeCount());
        assertEquals(tool.getStoredPower(), status.storedEnergy());
        assertEquals(tool.getMaxStoredPower(), status.maxEnergy());
        assertEquals(tool.getAveragePowerInjection(), status.averageInput());
        assertEquals(tool.getAveragePowerUsage(), status.averageUsage());
        assertEquals(tool.getChannelsUsed(), status.channelsUsed());
        assertEquals(
            tool.getGroupedMachines()
                .size(),
            status.machines()
                .size());
        for (MachineGroup group : tool.getGroupedMachines()) {
            NetworkStatus.Machine actual = status.machines()
                .stream()
                .filter(machine -> machine.missingChannel() == group.isMissingChannel())
                .findFirst()
                .orElseThrow();
            assertEquals(
                "hopper",
                actual.resource()
                    .registryPath());
            assertNotNull(
                actual.resource()
                    .itemKey());
            assertEquals(group.getCount(), actual.count());
            assertEquals(group.getIdlePowerUsage(), actual.idlePower());
        }

        assertFalse(unlimited.channelsEnabled());
        assertNull(unlimited.channelsUsed());
        assertEquals(
            1,
            unlimited.machines()
                .size());
        assertNull(
            unlimited.machines()
                .getFirst()
                .missingChannel());
    }

    @Test
    void oversizedGridSkipsPotentiallyUnboundedPowerProviderRefresh() {
        Grid grid = mock(Grid.class);
        IAEGrid web = (IAEGrid) grid;
        when(web.web$getNetworkStatus()).thenCallRealMethod();
        PathingService pathing = mock(PathingService.class);
        when(grid.getPathingService()).thenReturn(pathing);
        when(pathing.getChannelMode()).thenReturn(ChannelMode.DEFAULT);
        IEnergyService energy = mock(IEnergyService.class);
        when(grid.getEnergyService()).thenReturn(energy);
        IGridNode hidden = mock(IGridNode.class, withSettings().stubOnly());
        when(grid.getNodes()).thenReturn(Collections.nCopies(NetworkStatus.MAX_NODES + 1, hidden));

        NetworkStatus status = web.web$getNetworkStatus();
        assertEquals(NetworkStatus.MAX_NODES + 1, status.nodeCount());
        assertTrue(status.truncated());
        assertNull(status.storedEnergy());
        verify(energy, never()).getStoredPower();
    }

    private static IGridNode machine(boolean hasChannel, double idlePower) {
        IGridNode node = mock(IGridNode.class);
        when(node.getVisualRepresentation()).thenReturn(AEItemKey.of(Items.HOPPER));
        when(node.meetsChannelRequirements()).thenReturn(hasChannel);
        when(node.getIdlePowerUsage()).thenReturn(idlePower);
        return node;
    }
}
