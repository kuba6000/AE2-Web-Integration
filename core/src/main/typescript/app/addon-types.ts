import type { AddonType } from './api-types.js';

export function isAddonTypeId(value: unknown): value is string {
    return typeof value === 'string' && value.length <= 512 && value.trim() !== '' && !/\p{Cc}/u.test(value);
}

/** Labels are mutable and may overlap across mods. Only an ID selects a type. */
export function addonLabels(types: Iterable<AddonType>) {
    const labels = new Map<string, string>();
    for (const type of types) labels.set(type.id, type.label || type.id);
    const seen = new Set<string>();
    const duplicates = new Set<string>();
    for (const label of labels.values()) {
        if (seen.has(label)) duplicates.add(label);
        seen.add(label);
    }
    for (const [id, label] of labels) if (duplicates.has(label)) labels.set(id, `${label} (${id})`);
    return labels;
}
