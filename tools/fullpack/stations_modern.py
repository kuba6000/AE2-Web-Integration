"""Independent furnace and fluid processing grids for Monifactory and ATM10."""

from pathlib import Path


def _key(minecraft: str, kind: str, resource: str, amount: int | None = None) -> str:
    field = '#c' if minecraft == '1.20.1' else '#t'
    quantity = '' if amount is None else f',"#":{amount}L'
    return f'{{"{field}":"ae2:{kind}",id:"minecraft:{resource}"{quantity}}}'


def _cell(minecraft: str, kind: str, stock: dict[str, int]) -> str:
    cell = 'item_storage_cell_1k' if kind == 'i' else 'fluid_storage_cell_1k'
    if minecraft == '1.20.1':
        keys = ','.join(_key(minecraft, kind, name) for name in stock)
        amounts = ','.join(f'{amount}L' for amount in stock.values())
        return (f'{{id:"ae2:{cell}",Count:1b,tag:{{ic:{sum(stock.values())}L,'
                f'keys:[{keys}],amts:[L;{amounts}]}}}}')
    stacks = ','.join(_key(minecraft, kind, name, amount) for name, amount in stock.items())
    return f'{{id:"ae2:{cell}",count:1,components:{{"ae2:storage_cell_inv":[{stacks}]}}}}'


def _pattern(minecraft: str, slot: int, item: str, result: str, fluid: str | None = None) -> str:
    inputs = _key(minecraft, 'i', item, 1)
    if fluid:
        inputs += ',' + _key(minecraft, 'f', fluid, 1000)
    output = _key(minecraft, 'i', result, 1)
    stack = f'{{Slot:{slot},id:"ae2:processing_pattern",'
    if minecraft == '1.20.1':
        return stack + f'Count:1b,tag:{{in:[{inputs}],out:[{output}]}}}}'
    return (stack + 'count:1,components:{"ae2:encoded_processing_pattern":'
            f'{{sparseInputs:[{inputs}],sparseOutputs:[{output}]}}}}}}')


def stations(minecraft: str, world: Path, x: int, y: int, z: int, *, furnace_only=False) -> list[str]:
    """Stock AE2 uses the furnace grid alone, without the stalled-job chest or Ender IO."""
    if minecraft not in ('1.20.1', '1.21.1'):
        raise ValueError(f'Unsupported modern fixture version {minecraft}')
    commands = []

    def place(dx: int, dy: int, dz: int, block: str) -> None:
        commands.append(f'setblock {x + dx} {y + dy} {z + dz} {block}')

    def grid(dz: int, cells: str) -> None:
        place(0, 0, dz, 'ae2:controller')
        place(0, 1, dz, f'ae2:drive{{inv:{{{cells}}}}}')
        place(0, 2, dz, 'ae2:creative_energy_cell')
        place(0, 3, dz, 'ae2:energy_cell')

    def processor(dx: int, dz: int, machine: str, name: str, pattern: str) -> None:
        place(dx, 0, dz, 'ae2:interface')
        place(dx, 1, dz, 'minecraft:hopper[facing=down]')
        place(dx, 2, dz, machine)
        place(dx, 3, dz, 'ae2:pattern_provider[push_direction=down]'
              f'{{customName:"{name}",patterns:[{pattern}]}}')

    items = _cell(minecraft, 'i', {'cobblestone': 32, 'iron_ingot': 8})
    grid(5, f'item0:{items}')
    place(-1, 0, 5, 'ae2:4k_crafting_storage{customName:"Forge"}')
    place(0, 0, 4, 'ae2:16k_crafting_storage{customName:"Forge"}')
    fuel = 'Count:8b' if minecraft == '1.20.1' else 'count:8'
    furnace = ('minecraft:furnace[facing=north]{CookTimeTotal:200s,'
               f'Items:[{{Slot:1b,id:"minecraft:coal",{fuel}}}]}}')
    processor(1, 5, furnace, 'Smelter', _pattern(minecraft, 0, 'cobblestone', 'stone'))
    if furnace_only:
        return commands

    hold = _pattern(minecraft, 0, 'iron_ingot', 'diamond')
    missing = _pattern(minecraft, 1, 'gold_ingot', 'emerald')
    place(0, 0, 7, 'minecraft:chest')
    place(0, 0, 6, 'ae2:pattern_provider[push_direction=south]'
          f'{{customName:"Hold",patterns:[{hold},{missing}]}}')

    buckets = _cell(minecraft, 'i', {'bucket': 8})
    fluids = _cell(minecraft, 'f', {'water': 16000, 'lava': 8000})
    grid(-5, f'item0:{buckets},item1:{fluids}')
    place(-1, 0, -5, 'ae2:16k_crafting_storage{customName:"Hydro"}')
    # Ender IO accepts empty buckets in both inputs. Keep the tank-fill slot full
    # so the provider's bucket goes to the tank-drain slot (2) for filling.
    full_stack = 'Count:16b' if minecraft == '1.20.1' else 'count:16'
    tank = ('enderio:fluid_tank{Items:{Size:4,Items:['
            f'{{Slot:0,id:"minecraft:bucket",{full_stack}}}]}}}}')
    processor(1, -5, tank, 'Bottler', _pattern(minecraft, 0, 'bucket', 'water_bucket', 'water'))
    processor(0, -6, tank, 'Lava', _pattern(minecraft, 0, 'bucket', 'lava_bucket', 'lava'))
    return commands
