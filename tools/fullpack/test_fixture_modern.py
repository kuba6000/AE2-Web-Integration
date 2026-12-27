from pathlib import Path
import unittest

from fixture_modern import export_bus, fixture


class ModernExportTests(unittest.TestCase):
    def test_device_flow_adds_a_filtered_bus_between_hydro_drive_and_empty_chest(self):
        for version, key in (('1.20.1', '#c'), ('1.21.1', '#t')):
            with self.subTest(version=version):
                baseline, *_ = fixture(version, Path('.'))
                blocks = {}
                for command in baseline:
                    if command.startswith('setblock '):
                        _, x, y, z, block = command.split(maxsplit=4)
                        blocks[int(x), int(y), int(z)] = block
                self.assertTrue(blocks[8, 74, 3].startswith('ae2:drive{'))
                self.assertNotIn((7, 74, 3), blocks)
                self.assertNotIn((6, 74, 3), blocks)
                self.assertNotIn('minecraft:apple', ''.join(baseline))

                chest, bus = export_bus(version)
                self.assertEqual(chest, 'setblock 6 74 3 minecraft:chest')
                self.assertTrue(bus.startswith('setblock 7 74 3 ae2:cable_bus{'))
                self.assertIn('cable:{id:"ae2:fluix_glass_cable"}', bus)
                self.assertIn('west:{id:"ae2:export_bus",config:[{', bus)
                self.assertIn(f'"{key}":"ae2:i"', bus)
                self.assertIn('id:"minecraft:apple","#":0L', bus)
