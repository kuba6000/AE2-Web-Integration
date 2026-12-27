import gzip
from pathlib import Path
import struct
import tempfile
import unittest
import zlib

from fixture_legacy import export_bus, seed_gtnh_export_bus


class LegacyExportBusTests(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.world = Path(folder.name)
        level = b'\x03\x00\x06SpawnX' + struct.pack('>i', -4) + b'\x03\x00\x06SpawnZ' + struct.pack('>i', 37)
        for name, value in [('tile.BlockCableBus', 607), ('tile.BlockController', 608),
                            ('item.ItemMultiPart', 5000), ('minecraft:apple', 260)]:
            key = b'\x02' + (name if ':' in name else 'appliedenergistics2:' + name).encode()
            level += b'\x03\x00\x01V' + struct.pack('>i', value) + b'\x08\x00\x01K' + struct.pack('>H', len(key)) + key
        (self.world / 'level.dat').write_bytes(gzip.compress(level))

    def test_nomi_places_chest_and_west_facing_apple_bus(self):
        chest, bus = export_bus(self.world, '1.12.2')
        self.assertEqual('setblock -10 66 35 minecraft:chest', chest)
        self.assertTrue(bus.startswith('setblock -9 66 35 appliedenergistics2:cable_bus 0 replace '))
        self.assertIn('"def:4":{id:"appliedenergistics2:part",Count:1b,Damage:260s}', bus)
        self.assertIn('"extra:4":{config:{"#0":{id:"minecraft:apple"', bus)

    def test_gtnh_patches_only_the_hydro_section_once(self):
        (self.world / 'region').mkdir()
        region = self.world / 'region/r.-1.0.mca'
        blocks, high = bytearray(4096), bytearray(2048)
        blocks[568], high[284] = 96, 2
        chunk = (b'\x07\x00\x03Add\x00\x00\x08\x00' + high
                 + b'\x07\x00\x04Data\x00\x00\x08\x00' + bytes(2048) + b'\x07\x00\x06Blocks\x00\x00\x10\x00' + blocks
                 + b'\x01\x00\x01Y\x04\x00\x09\x00\x0cTileEntities\x0a\x00\x00\x00\x01\x00')
        data = zlib.compress(chunk)
        header = bytearray(8192)
        struct.pack_into('>I', header, 4 * (31 + 64), 513)
        region.write_bytes(header + (struct.pack('>IB', len(data) + 1, 2) + data).ljust(4096, b'\0'))
        seed_gtnh_export_bus(self.world)
        result = zlib.decompress(region.read_bytes()[8197:])
        self.assertEqual(0x20, result[10 + 283])
        self.assertEqual(95, result[10 + 2048 + 11 + 2048 + 13 + 567])
        self.assertIn(b'TileEntities\x0a\x00\x00\x00\x02', result)
        self.assertIn(b'BlockCableBus', result)
        self.assertIn(b'extra:4\x0a\x00\x06config\x0a\x00\x02#0', result)
        self.assertEqual(['setblock -10 66 35 minecraft:chest'], export_bus(self.world, '1.7.10'))
        with self.assertRaises(ValueError):
            seed_gtnh_export_bus(self.world)
