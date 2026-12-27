"""Native AE2 crafting fixtures for Monifactory and ATM10."""

import json
from pathlib import Path

from stations_modern import _key, stations


def world_settings(minecraft: str) -> dict[str, str]:
    if minecraft != '1.20.1':
        return {}
    # Monifactory's Lost Cities spawn search starts at Y=66. Put the surface at Y=71.
    layers = [
        {'block': 'minecraft:bedrock', 'height': 1},
        {'block': 'minecraft:stone', 'height': 131},
        {'block': 'minecraft:dirt', 'height': 3},
        {'block': 'minecraft:grass_block', 'height': 1},
    ]
    return {'generator-settings': json.dumps({
        'biome': 'minecraft:plains', 'layers': layers, 'lakes': False, 'features': False,
    })}


def _clay_inputs(ball: str) -> str:
    return ','.join(ball if slot in (0, 1, 3, 4) else '{}' for slot in range(9))


def platform():
    return ['forceload add 8 8', 'setworldspawn 8 73 6', 'fill 1 72 1 15 72 15 minecraft:smooth_stone']


def export_bus(minecraft: str) -> list[str]:
    """Add the apple export beside Hydro's drive only during device-flow checks."""
    if minecraft not in ('1.20.1', '1.21.1'):
        raise ValueError(f'Unsupported modern fixture version {minecraft}')
    # AE2 stores type-only filters as zero-quantity generic stacks.
    apple = _key(minecraft, 'i', 'apple', 0)
    return [
        'setblock 6 74 3 minecraft:chest',
        'setblock 7 74 3 ae2:cable_bus{cable:{id:"ae2:fluix_glass_cable"},'
        f'west:{{id:"ae2:export_bus",config:[{apple}]}}}}',
    ]


def fixture(minecraft: str, world: Path) -> tuple[list[str], str, int, str, int, int]:
    raw, stock, product = 'minecraft:clay_ball', 256, 'minecraft:clay'
    if minecraft == '1.20.1':
        cell = (f'{{id:"ae2:item_storage_cell_1k",Count:1b,tag:{{ic:{stock}L,'
                f'keys:[{{"#c":"ae2:i",id:"{raw}"}}],amts:[L;{stock}L]}}}}')
        inputs = _clay_inputs(f'{{id:"{raw}",Count:1b}}')
        pattern = ('{Slot:0,id:"ae2:crafting_pattern",Count:1b,tag:{'
                   f'in:[{inputs}],'
                   f'out:{{id:"{product}",Count:1b}},recipe:"{product}"}}}}')
    elif minecraft == '1.21.1':
        cell = ('{id:"ae2:item_storage_cell_1k",count:1,components:{"ae2:storage_cell_inv":'
                f'[{{"#t":"ae2:i",id:"{raw}","#":{stock}L}}]}}}}')
        inputs = _clay_inputs(f'{{id:"{raw}",count:1}}')
        pattern = ('{Slot:0,id:"ae2:crafting_pattern",count:1,components:{"ae2:encoded_crafting_pattern":{'
                   f'inputs:[{inputs}],'
                   f'result:{{id:"{product}",count:1}},recipeId:"{product}",'
                   'canSubstitute:0b,canSubstituteFluids:0b}}}')
    else:
        raise ValueError(f'Unsupported modern fixture version {minecraft}')

    commands = platform() + [
        'setblock 8 73 8 ae2:controller',
        'setblock 8 73 9 ae2:creative_energy_cell',
        'setblock 7 73 8 ae2:1k_crafting_storage{customName:"Assembly"}',
        f'setblock 8 73 7 ae2:drive{{inv:{{item0:{cell}}}}}',
        'setblock 10 73 8 ae2:molecular_assembler',
        f'setblock 9 73 8 ae2:pattern_provider{{customName:"Assembler",patterns:[{pattern}]}}',
    ]
    commands.extend(stations(minecraft, world, 8, 73, 8))
    return commands, raw, stock, product, 4, 1
