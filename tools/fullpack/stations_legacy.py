"""Separate furnace and bucket-filling grids for the legacy fullpack fixture."""

import gzip
from pathlib import Path

from fixture_legacy import _item_id


def stations(minecraft: str, world: Path, x: int, y: int, z: int) -> list[str]:
    """Build B and C on opposite sides of the spawn-chunk platform."""
    if minecraft not in ('1.7.10', '1.12.2'):
        raise ValueError(f'Unsupported legacy Minecraft version {minecraft}')
    gtnh = minecraft == '1.7.10'
    level = gzip.decompress((world / 'level.dat').read_bytes()) if gtnh else b''
    ae = 'appliedenergistics2:'
    controller = ae + ('tile.BlockController' if gtnh else 'controller')
    power = ae + ('tile.BlockCreativeEnergyCell' if gtnh else 'creative_energy_cell')
    drive = ae + ('tile.BlockDrive' if gtnh else 'drive')
    interface = ae + ('tile.BlockInterface' if gtnh else 'interface')
    item_cell = ae + ('item.ItemBasicStorageCell.1k' if gtnh else 'storage_cell_1k')
    fluid_cell = 'ae2fc:multi_fluid_storage1' if gtnh else ae + 'fluid_storage_cell_1k'
    encoded = ae + ('item.ItemEncodedPattern' if gtnh else 'encoded_pattern')
    direction = 'pointAt:6' if gtnh else 'omniDirectional:1b'
    commands = []

    def place(dx: int, dy: int, dz: int, block: str, data: str = '', meta: int = 0) -> None:
        suffix = f' {meta} replace {{{data}}}' if data else ''
        commands.append(f'setblock {x + dx} {y + dy} {z + dz} {block}{suffix}')

    def stack(name: str, tag: str = '', count: int = 1, extra: str = '') -> str:
        item = _item_id(level, name) if gtnh else f'"{name}"'
        payload = ',tag:{' + tag + '}' if tag else ''
        return f'{{{extra}id:{item},Count:{count}b,Damage:0s{payload}}}'

    def cell(name: str, stock: dict[str, int]) -> str:
        # UEL shares the item counters across channels. GTNH uses ft/fc for fluids.
        prefix = 'f' if gtnh and name == fluid_cell else 'i'
        quote = '' if gtnh else '"'
        tags = [f'{prefix}t:{len(stock)}s', f'{prefix}c:{sum(stock.values())}L']
        for i, (resource, amount) in enumerate(stock.items()):
            entry = (f'{{FluidName:"{resource}",Cnt:{amount}L}}' if name == fluid_cell
                     else stack('minecraft:' + resource))
            tags.extend((f'{quote}#{i}{quote}:{entry}', f'{quote}@{i}{quote}:{amount}L'))
        return stack(name, ','.join(tags))

    def provider(name: str, recipes: list[tuple[str, str]], fluid: str = '') -> str:
        patterns = []
        for slot, (source, product) in enumerate(recipes):
            # AE2FC reads generic AE stacks with long quantities in both lists.
            generic = 'StackType:"item",Cnt:1L,' if fluid else ''
            inputs = stack('minecraft:' + source, extra=generic)
            if fluid:
                inputs += f',{{StackType:"fluid",FluidName:"{fluid}",Cnt:1000L}}'
            output = stack('minecraft:' + product, extra=generic)
            recipe = f'crafting:0b,in:[{inputs}],out:[{output}]'
            pattern = stack('ae2fc:fluid_encoded_pattern' if fluid else encoded, recipe,
                            extra='' if gtnh else f'Slot:{slot},')
            patterns.append(f'#{slot}:{pattern}' if gtnh else pattern)
        inventory = ','.join(patterns)
        if not gtnh:
            inventory = f'Items:[{inventory}]'
        return f'customName:"{name}",{direction},patterns:{{{inventory}}}'

    def return_path(dx: int, dz: int) -> None:
        place(dx, 0, dz, interface, f'customName:"Return",{direction}')
        place(dx, 1, dz, 'minecraft:hopper')

    def cpu(dz: int, name: str, capacity_k: int) -> None:
        block = 'tile.BlockCraftingStorage' if gtnh else f'crafting_storage_{capacity_k}k'
        meta = {4: 1, 16: 2}[capacity_k] if gtnh else 0
        place(0, 0, dz, ae + block, f'customName:"{name}"', meta)

    # Each controller column connects the provider above the machine to its
    # return interface below. Only the machine can accept the provider's inputs.
    for dz, power_z in ((5, 4), (-5, -4)):
        for dy in range(4):
            place(0, dy, dz, controller)
        place(0, 1, power_z, power)

    cpu(4, 'Forge', 4)
    cpu(6, 'Forge', 16)
    stock = cell(item_cell, {'cobblestone': 32, 'iron_ingot': 8})
    place(-1, 0, 5, drive, f'inv:{{item0:{stock}}}')
    return_path(1, 5)
    fuel = stack('minecraft:coal', count=8, extra='Slot:1b,')
    place(1, 2, 5, 'minecraft:furnace', f'Items:[{fuel}],CookTimeTotal:200s', meta=2)
    place(1, 3, 5, interface, provider('Smelter', [('cobblestone', 'stone')]))
    place(-2, 2, 5, 'minecraft:chest')
    place(-1, 2, 5, interface, provider('Hold', [('iron_ingot', 'diamond'), ('gold_ingot', 'emerald')]))

    cpu(-4, 'Hydro', 16)
    buckets = cell(item_cell, {'bucket': 8})
    fluids = cell(fluid_cell, {'water': 16000, 'lava': 8000})
    place(-1, 0, -5, drive, f'inv:{{item0:{buckets},item1:{fluids}}}')
    for dx, dz, fluid in ((1, -5, 'water'), (0, -6, 'lava')):
        return_path(dx, dz)
        # Nomi has fluid cells but no AE2FC. Fill buckets from finite tank
        # stock there. GTNH delivers the fluid with each empty bucket instead.
        if gtnh:
            place(dx, 2, dz, 'EnderIO:blockTank')
        else:
            place(dx, 2, dz, 'enderio:block_tank', f'tank:{{FluidName:"{fluid}",Amount:8000}}')
        pattern = provider(fluid.title(), [('bucket', fluid + '_bucket')], fluid if gtnh else '')
        place(dx, 3, dz, 'ae2fc:fluid_interface' if gtnh else interface, pattern)
    return commands
