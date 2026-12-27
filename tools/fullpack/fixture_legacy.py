"""Native AE2 command fixtures for GTNH Daily 824 and Nomi-CEu 1.7.7."""

import gzip
from pathlib import Path
import struct
import zlib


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
    return str(_forge_id(level, name)) + 's'


def _forge_id(level: bytes, name: str) -> int:
    # Forge 1.7.10 saves each numeric item ID (V) before its item-prefixed key (K).
    key = b'\x02' + name.encode('ascii')
    offset = level.find(b'\x08\x00\x01K' + len(key).to_bytes(2, 'big') + key)
    if offset < 8 or level[offset - 8:offset - 4] != b'\x03\x00\x01V':
        raise ValueError(f'Missing Forge item ID for {name}')
    return int.from_bytes(level[offset - 4:offset], 'big')


def export_bus(world: Path, version: str) -> list[str]:
    """Place Hydro's empty destination and, on Nomi, the multipart cable itself."""
    x, z = spawn_chunk(gzip.decompress((world / 'level.dat').read_bytes()))
    chest = f'setblock {x - 2} 66 {z - 5} minecraft:chest'
    if version == '1.7.10':
        return [chest]
    if version != '1.12.2':
        raise ValueError(f'Unsupported legacy Minecraft version {version}')
    # CableBusContainer uses location 6 for the centre and 4 for WEST.
    bus = (f'setblock {x - 1} 66 {z - 5} appliedenergistics2:cable_bus 0 replace '
           '{"def:6":{id:"appliedenergistics2:part",Count:1b,Damage:16s},"extra:6":{},'
           '"def:4":{id:"appliedenergistics2:part",Count:1b,Damage:260s},'
           '"extra:4":{config:{"#0":{id:"minecraft:apple",Count:1b,Damage:0s,Cnt:1L}}}}')
    return [chest, bus]


def seed_gtnh_export_bus(world: Path) -> None:
    """Seed only a stopped, restored GTNH test copy. 1.7.10 setblock splits even quoted keys at ':'."""
    level = gzip.decompress((world / 'level.dat').read_bytes())
    cx, cz = spawn_chunk(level)
    x, z = cx - 1, cz - 5
    region = world / 'region' / f'r.{x // 512}.{z // 512}.mca'
    with region.open('r+b') as file:
        file.seek(4 * (x // 16 % 32 + 32 * (z // 16 % 32)))
        location = int.from_bytes(file.read(4), 'big')
        offset, capacity = (location >> 8) * 4096, (location & 255) * 4096
        file.seek(offset)
        length, compression = struct.unpack('>IB', file.read(5))
        if offset < 8192 or compression != 2 or not 1 < length <= capacity - 4:
            raise ValueError('Unexpected GTNH spawn chunk record')
        chunk = bytearray(zlib.decompress(file.read(length - 1)))

        # The pinned Forge writer ends each section with Blocks then Y. The existing
        # controller provides both a location check and an allocated high nibble array.
        end = chunk.index(b'\x01\x00\x01Y\x04\x00')
        low = end - 4096
        blocks_tag = b'\x07\x00\x06Blocks\x00\x00\x10\x00'
        data_tag = b'\x07\x00\x04Data\x00\x00\x08\x00'
        high_tag = b'\x07\x00\x03Add\x00\x00\x08\x00'
        data = low - len(blocks_tag) - 2048
        high = data - len(data_tag) - 2048
        if (high < len(high_tag) or chunk[high - len(high_tag):high] != high_tag
                or chunk[data - len(data_tag):data] != data_tag or chunk[low - len(blocks_tag):low] != blocks_tag):
            raise ValueError('Unexpected GTNH section layout')

        # The spawn chunk centre is always local x=8. Its western neighbour
        # occupies the upper half of the byte shared by two adjacent blocks.
        index = (66 % 16 * 16 + z % 16) * 16 + x % 16
        controller = chunk[low + index + 1] + ((chunk[high + (index + 1) // 2] & 15) << 8)
        if (controller != _forge_id(level, 'appliedenergistics2:tile.BlockController')
                or chunk[low + index] or chunk[high + index // 2] & 0xf0 or chunk[data + index // 2] & 0xf0):
            raise ValueError('Expected empty space west of the Hydro controller')
        block = _forge_id(level, 'appliedenergistics2:tile.BlockCableBus')
        chunk[low + index] = block & 255
        chunk[high + index // 2] |= (block >> 8) << 4

        def stack(item, damage):
            return (b'\x02\x00\x02id' + struct.pack('>H', item) + b'\x01\x00\x05Count\x01'
                    + b'\x02\x00\x06Damage' + struct.pack('>H', damage))

        part = _forge_id(level, 'appliedenergistics2:item.ItemMultiPart')
        tile = b'\x08\x00\x02id\x00\x0dBlockCableBus'
        for axis, value in zip(b'xyz', (x, 66, z)):
            tile += b'\x03\x00\x01' + bytes([axis]) + struct.pack('>i', value)
        tile += (b'\x0a\x00\x05def:6' + stack(part, 16) + b'\x00\x0a\x00\x07extra:6\x00'
                 + b'\x0a\x00\x05def:4' + stack(part, 260) + b'\x00\x0a\x00\x07extra:4'
                 + b'\x0a\x00\x06config\x0a\x00\x02#0' + stack(_forge_id(level, 'minecraft:apple'), 0)
                 + b'\x08\x00\x09StackType\x00\x04item\x04\x00\x03Cnt' + struct.pack('>q', 1) + bytes(4))
        entities = b'\x09\x00\x0cTileEntities\x0a'
        count = chunk.index(entities) + len(entities)
        struct.pack_into('>I', chunk, count, struct.unpack_from('>I', chunk, count)[0] + 1)
        chunk[count + 4:count + 4] = tile
        data = zlib.compress(chunk)
        if len(data) + 5 > capacity:
            raise ValueError('GTNH export bus exceeds the allocated spawn chunk sectors')
        file.seek(offset)
        file.write(struct.pack('>IB', len(data) + 1, 2) + data)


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
