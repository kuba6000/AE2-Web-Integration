"""Native AE2 command fixtures for GTNH Daily 824 and Nomi-CEu 1.7.7."""

import gzip
from pathlib import Path
import struct


def enable_nomi_tickets(game: Path):
    """Allow AE2WTLib to keep the QA controller ticking while the server is empty."""
    config = game / 'config/AE2WirelessTerminals.cfg'
    contents = config.read_text(encoding='utf-8') if config.exists() else 'general {\n    B:EnableControllerChunkLoading=false\n}\n'
    setting = 'B:EnableControllerChunkLoading='
    contents = contents.replace(setting + 'false', setting + 'true')
    if setting + 'true' not in contents:
        raise ValueError('Missing Nomi controller chunk-loading option')
    config.write_text(contents, encoding='utf-8')


def seed_nomi_ticket(world: Path):
    """Forge 1.12 stops ticking tile entities after 300 ticks without players or tickets.

    Console placement skips the player's placement event. Give AE2WTLib the corresponding
    NORMAL ticket for the assembly controller when restoring this newly generated world.
    """
    file = world / 'forcedchunks.dat'
    root = b'\x0a\x00\x00\x09\x00\x0aTicketList'
    if file.exists() and file.read_bytes() != root + bytes(6):
        raise ValueError('Refusing to replace existing Forge tickets')
    x, z = spawn_chunk(gzip.decompress((world / 'level.dat').read_bytes()))
    compound_list = b'\x0a\x00\x00\x00\x01'
    ticket = (root + compound_list + b'\x08\x00\x05Owner\x00\x08ae2wtlib\x09\x00\x07Tickets' + compound_list
              + b'\x01\x00\x04Type\x00\x01\x00\x0eChunkListDepth\x19\x0a\x00\x07ModData')
    for axis, value in zip(b'xyz', (x, 65, z)):
        ticket += b'\x03\x00\x06' + bytes([axis]) + b'Coord' + struct.pack('>i', value)
    file.write_bytes(ticket + bytes(4))


def spawn_chunk(level: bytes) -> tuple[int, int]:
    # Moving spawn alone does not load a distant chunk.
    def center(axis):
        marker = b'\x03\x00\x06Spawn' + axis
        start = level.index(marker) + len(marker)
        coordinate = int.from_bytes(level[start:start + 4], 'big', signed=True)
        return coordinate // 16 * 16 + 8
    return center(b'X'), center(b'Z')


def _item_id(level: bytes, name: str) -> str:
    # Forge 1.7.10 saves each numeric item ID (V) before its item-prefixed key (K).
    key = b'\x02' + name.encode('ascii')
    offset = level.find(b'\x08\x00\x01K' + len(key).to_bytes(2, 'big') + key)
    if offset < 8 or level[offset - 8:offset - 4] != b'\x03\x00\x01V':
        raise ValueError(f'Missing Forge item ID for {name}')
    return str(int.from_bytes(level[offset - 4:offset], 'big')) + 's'


def fixture(minecraft: str, world: Path) -> tuple[list[str], str, int, str, int, int]:
    """Build three networks in the fresh world's original spawn chunk."""
    if minecraft not in ('1.7.10', '1.12.2'):
        raise ValueError(f'Unsupported legacy Minecraft version {minecraft}')
    gtnh = minecraft == '1.7.10'
    level = gzip.decompress((world / 'level.dat').read_bytes())
    raw, product = 'minecraft:log', 'minecraft:planks'
    stock = 64
    output = 2 if gtnh else 4

    def stack(name, tag='', quantity=1, slot=''):
        item = _item_id(level, name) if gtnh else f'"{name}"'
        extra = ',tag:{' + tag + '}' if tag else ''
        return f'{{{slot}id:{item},Count:{quantity}b,Damage:0s{extra}}}'

    cell = 'item.ItemBasicStorageCell.1k' if gtnh else 'storage_cell_1k'
    encoded = 'item.ItemEncodedPattern' if gtnh else 'encoded_pattern'
    cell_slot, cell_count = ('#0', '@0') if gtnh else ('"#0"', '"@0"')
    contents = f'it:1s,ic:{stock}L,{cell_slot}:{stack(raw)},{cell_count}:{stock}L'
    drive = '{inv:{item0:' + stack('appliedenergistics2:' + cell, contents) + '}}'
    inputs = stack(raw) + ',{}' * 8
    recipe = f'crafting:1b,in:[{inputs}],out:[{stack(product, quantity=output)}]'
    pattern = stack('appliedenergistics2:' + encoded, recipe, slot='' if gtnh else 'Slot:0,')
    patterns = '#0:' + pattern if gtnh else f'Items:[{pattern}]'
    direction = 'pointAt:6,' if gtnh else 'omniDirectional:1b,'
    interface = '{customName:"Assembler",' + direction + 'patterns:{' + patterns + '}}'

    cx, cz = spawn_chunk(level)
    commands = [f'setworldspawn {cx - 2} 65 {cz}']
    for x in range(cx - 7, cx + 8):
        for z in range(cz - 7, cz + 8):
            commands.append(f'setblock {x} 64 {z} minecraft:stone')
    if gtnh:
        # Forge suspends tile updates in an empty dimension without a chunk ticket.
        commands.append(f'setblock {cx - 4} 65 {cz} witchery:poppetshelf')

    def place(x, z, old, new, data=''):
        block = 'tile.Block' + old if gtnh else new
        suffix = ' 0 replace ' + data if data else ''
        commands.append(f'setblock {cx + x} 65 {cz + z} appliedenergistics2:{block}{suffix}')

    place(-1, 0, 'CreativeEnergyCell', 'creative_energy_cell')
    place(0, 0, 'Controller', 'controller')
    place(0, -1, 'Drive', 'drive', drive)
    place(0, 1, 'CraftingStorage', 'crafting_storage_1k', '{customName:"Assembly"}')
    place(1, 0, 'Interface', 'interface', interface)
    place(2, 0, 'MolecularAssembler', 'molecular_assembler')
    from stations_legacy import stations
    commands.extend(stations(minecraft, world, cx, 65, cz))
    return commands, raw, stock, product, 1, output
