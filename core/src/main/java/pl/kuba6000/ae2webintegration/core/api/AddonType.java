package pl.kuba6000.ae2webintegration.core.api;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import com.github.bsideup.jabel.Desugar;

/**
 * Native type of an addon resource. Quantities remain in native units.
 *
 * @param id    Case-sensitive identifier scoped to the adapter. On 1.12.2 this is the registered channel class name.
 * @param label Display text, which can change independently of the identifier.
 */
@Desugar
public record AddonType(@NotNull String id, @NotNull String label) {

    public static boolean validId(@Nullable String value) {
        if (value == null || value.length() > 512) return false;
        boolean visible = false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isISOControl(c)) return false;
            if (!Character.isSpaceChar(c) && c != '\uFEFF') visible = true;
        }
        return visible;
    }

    public static @Nullable AddonType of(@Nullable String id, @Nullable String label) {
        if (!validId(id)) return null;
        return new AddonType(id, validId(label) ? label : id);
    }
}
