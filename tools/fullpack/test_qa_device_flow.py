import gzip
from pathlib import Path
import tempfile
import unittest
from unittest.mock import Mock, patch

from qa_api import CheckFailed
from qa_device_flow import deliveries, exercise


class DeviceFlowTests(unittest.TestCase):
    def test_hoppers_target_the_two_hydro_returns_in_each_fixture(self):
        level = b'\x03\x00\x06SpawnX' + (-4).to_bytes(4, 'big', signed=True)
        level += b'\x03\x00\x06SpawnZ' + (37).to_bytes(4, 'big')
        level += b'\x03\x00\x01V\x00\x00\x01\x09\x08\x00\x01K\x00\x15\x02minecraft:iron_ingot'
        level += b'\x03\x00\x01V\x00\x00\x01\x04\x08\x00\x01K\x00\x10\x02minecraft:apple'
        with tempfile.TemporaryDirectory() as folder:
            world = Path(folder)
            (world / 'level.dat').write_bytes(gzip.compress(level))
            for version, item in [('1.7.10', '265s'), ('1.12.2', '"minecraft:iron_ingot"')]:
                east, north = deliveries(world, version)
                self.assertEqual(((-7, 65, 35), 1), east[:2])
                self.assertEqual(((-8, 65, 34), 2), north[:2])
                self.assertIn('setblock -6 65 35 minecraft:hopper 4 replace ', east[2])
                self.assertIn('setblock -8 65 33 minecraft:hopper 3 replace ', north[2])
                apple = '260s' if version == '1.7.10' else '"minecraft:apple"'
                self.assertIn(f'Slot:1b,id:{apple},Count:3b,Damage:0s', east[2])
                self.assertNotIn('Slot:1b', north[2])
                self.assertIn(f'id:{item},Count:2b,Damage:0s', north[2])
            for version, quantity, apples in [('1.20.1', 'Count:2b', 'Count:3b'), ('1.21.1', 'count:2', 'count:3')]:
                east, north = deliveries(world, version)
                self.assertIn('setblock 10 73 3 minecraft:hopper[facing=west]', east[2])
                self.assertIn('setblock 8 73 1 minecraft:hopper[facing=south]', north[2])
                self.assertIn(f'Slot:1b,id:"minecraft:apple",{apples}', east[2])
                self.assertNotIn('Slot:1b', north[2])
                self.assertIn(f'id:"minecraft:iron_ingot",{quantity}', north[2])

    def setUp(self):
        self.rows = [dict(deviceId=str(n), dimension='minecraft:overworld', x=x, y=73, z=z,
                          side='NONE', type='interface', name=None, input=str(n), output='0',
                          inputOperations='1', outputOperations='0') for n, x, z in [(1, 9, 3), (2, 8, 2)]]
        self.rows.append(dict(deviceId='3', dimension='minecraft:overworld', x=8, y=73, z=4, side='NONE',
                              type='ae2:pattern_provider', name='Intake', input='4', output='0',
                              inputOperations='1', outputOperations='0'))
        self.bus = dict(deviceId='4', dimension='minecraft:overworld', x=7, y=74, z=3, side='WEST',
                        type='ae2:export_bus', name=None, input='0', output='3',
                        inputOperations='0', outputOperations='3')
        apple = dict(registryNamespace='minecraft', registryPath='apple', itemKey='fruit')
        iron = dict(registryNamespace='minecraft', registryPath='iron_ingot', quantity=7, itemKey='iron')
        iron_total = dict(input='7', output='0', inputOperations='3', outputOperations='0')
        apple_total = dict(input='3', output='3', inputOperations='2', outputOperations='3')
        self.network = dict(data=[iron, apple], activity={'iron': iron_total, 'fruit': apple_total}, windowEnd=456)
        self.paths = {'fluids': '/grids/g', 'assembly': '/grids/a'}
        self.assembly = []
        exports = [self.bus, dict(self.rows[0], input='3', inputOperations='2')]
        self.api = Mock()
        self.api.request.side_effect = [
            dict(isFlowTracked=True, deviceFlowTracked=True, flowFlushIntervalSeconds=60),
            dict(recent=None), dict(recent={'flowSince': 123}), [], [iron],
            dict(data=[iron], activity={'iron': iron_total}, windowEnd=123), self.network,
            [dict(self.rows[0], inputOperations='3'), *self.rows[1:], self.bus],
            self.rows,
            *[dict(data=[iron], activity={'iron': dict(input=str(n), output='0',
                  inputOperations='1', outputOperations='0')}) for n in (1, 2, 4)],
            exports,
            dict(data=[apple], activity={'fruit': dict(input='0', output='3',
                 inputOperations='0', outputOperations='3')}),
            dict(data=[apple], activity={'fruit': dict(input='3', output='0',
                 inputOperations='2', outputOperations='0')}),
            [], self.assembly, exports, None]
        sleep = patch('qa_api.time.sleep')
        sleep.start()
        self.addCleanup(sleep.stop)

    def test_waits_for_capture_and_reads_all_device_histories_at_one_window_end(self):
        result = exercise(self.api, self.paths, Mock(), None, '1.21.1')
        self.assertEqual(self.rows, result['devices'])
        self.api.request.assert_any_call('/grids/g/tracking/devices?minutes=60&until=456')
        self.assertEqual('7', result['total']['input'])
        self.assertEqual('3', result['total']['inputOperations'])
        self.assertEqual('fruit', result['export']['itemKey'])
        self.assertEqual('3', result['export']['total']['output'])
        for key in ('iron', 'fruit'):
            self.api.request.assert_any_call('/grids/g/tracking/devices?minutes=60&until=456&itemKey=' + key)
        for device in ('1', '2', '3', '4'):
            self.api.request.assert_any_call(
                '/grids/g/tracking/resources?deviceId=' + device + '&minutes=60&sort=NAME&until=456', envelope=True)

        self.api.request.assert_any_call('/grids/a/tracking/devices?minutes=60&until=456&itemKey=fruit')
        self.api.request.assert_any_call('/grids/a/tracking/resources?deviceId=4&minutes=60&until=456')

        self.api.request.assert_any_call('/grids/g/tracking/devices?minutes=60&until=456&itemKey=fruit&archive=true')
        self.api.request.assert_any_call('/grids/a/tracking/devices?minutes=60&until=456&after=4',
                                         expected=409, api_status='STALE_CURSOR')

    def test_rejects_hydro_bus_history_on_the_assembly_grid(self):
        self.assembly.append({'itemKey': 'fruit'})
        with self.assertRaisesRegex(CheckFailed, 'assembly'):
            exercise(self.api, self.paths, Mock(), None, '1.21.1')

    def test_rejects_export_on_the_wrong_face(self):
        self.bus['side'] = 'EAST'
        with self.assertRaisesRegex(CheckFailed, 'WEST'):
            exercise(self.api, self.paths, Mock(), None, '1.21.1')

    def test_rejects_wrong_export_operation_count_even_with_three_apples(self):
        self.bus['outputOperations'] = '2'
        with self.assertRaisesRegex(CheckFailed, '3 apple'):
            exercise(self.api, self.paths, Mock(), None, '1.21.1')

    def test_rejects_apple_totals_that_disagree_with_the_export_bus(self):
        self.network['activity']['fruit']['output'] = '4'
        with self.assertRaisesRegex(CheckFailed, 'Apple totals'):
            exercise(self.api, self.paths, Mock(), None, '1.21.1')

    def test_detects_an_unattributed_provider_even_with_a_correct_inventory(self):
        self.rows[2]['type'] = 'ae2:interface'
        with self.assertRaisesRegex(CheckFailed, 'Expected named ME Pattern Provider'):
            exercise(self.api, self.paths, Mock(), None, '1.21.1')

    def test_rejects_swapped_host_amounts_even_when_grid_total_is_correct(self):
        self.rows[0]['input'], self.rows[1]['input'] = '2', '1'
        with self.assertRaisesRegex(CheckFailed, 'Expected 1 accepted iron'):
            exercise(self.api, self.paths, Mock(), None, '1.21.1')

    def test_rejects_inconsistent_operation_counts_in_device_history(self):
        self.rows[1]['inputOperations'] = '2'
        with self.assertRaisesRegex(CheckFailed, 'Iron history for device 2'):
            exercise(self.api, self.paths, Mock(), None, '1.21.1')
