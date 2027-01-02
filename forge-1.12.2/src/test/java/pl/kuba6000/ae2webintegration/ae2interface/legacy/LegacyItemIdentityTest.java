package pl.kuba6000.ae2webintegration.ae2interface.legacy;

import static org.junit.jupiter.api.Assertions.assertEquals;

import static org.junit.jupiter.api.Assertions.assertNotNull;

import net.minecraft.init.Bootstrap;
import net.minecraft.init.Blocks;
import net.minecraft.item.ItemStack;
import net.minecraftforge.fluids.FluidRegistry;
import net.minecraftforge.fluids.FluidStack;

import org.junit.jupiter.api.Test;

import appeng.fluids.util.AEFluidStack;
import appeng.util.item.AEItemStack;
import pl.kuba6000.ae2webintegration.core.identity.StableKey;

class LegacyItemIdentityTest {

    @Test
    void nativeAndStandaloneKeysPreserveMetadataAndFluidTokens() {
        Bootstrap.register();
        ItemStack wool = new ItemStack(Blocks.WOOL, 27, 14);
        FluidStack water = new FluidStack(FluidRegistry.WATER, 1000);
        StableKey item = StableKey.parse("pM7ogxHutuA58ldUNLy65A");
        StableKey fluid = StableKey.parse("Sbr-SZzrwlToDGVw_WJ_7w");
        assertEquals(item, LegacyItemIdentity.encode(wool));
        AEItemStack nativeWool = AEItemStack.fromItemStack(wool);
        assertNotNull(nativeWool);
        assertEquals(item, LegacyItemIdentity.encode(nativeWool));
        assertEquals(fluid, LegacyItemIdentity.encode(water));
        assertEquals(fluid, LegacyItemIdentity.encode(AEFluidStack.fromFluidStack(water)));
    }
}
