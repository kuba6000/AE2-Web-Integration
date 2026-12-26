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
        with tempfile.TemporaryDirectory() as folder:
            world = Path(folder)
            (world / 'level.dat').write_bytes(gzip.compress(level))
            for version, item in [('1.7.10', '265s'), ('1.12.2', '"minecraft:iron_ingot"')]:
                east, north = deliveries(world, version)
                self.assertEqual(((-7, 65, 35), 1), east[:2])
                self.assertEqual(((-8, 65, 34), 2), north[:2])
                self.assertIn('setblock -6 65 35 minecraft:hopper 4 replace ', east[2])
                self.assertIn('setblock -8 65 33 minecraft:hopper 3 replace ', north[2])
                self.assertIn(f'id:{item},Count:2b,Damage:0s', north[2])
            for version, quantity in [('1.20.1', 'Count:2b'), ('1.21.1', 'count:2')]:
                east, north = deliveries(world, version)
                self.assertIn('setblock 10 73 3 minecraft:hopper[facing=west]', east[2])
                self.assertIn('setblock 8 73 1 minecraft:hopper[facing=south]', north[2])
                self.assertIn(f'id:"minecraft:iron_ingot",{quantity}', north[2])

    def setUp(self):
        self.rows = [dict(deviceId=str(n), dimension='minecraft:overworld', x=x, y=73, z=z,
                          side='NONE', type='interface', name=None, input=str(n), output='0',
                          inputOperations='1', outputOperations='0') for n, x, z in [(1, 9, 3), (2, 8, 2)]]
        self.rows.append(dict(deviceId='3', dimension='minecraft:overworld', x=8, y=73, z=4, side='NONE',
                              type='ae2:pattern_provider', name='Intake', input='4', output='0',
                              inputOperations='1', outputOperations='0'))
        self.api = Mock()
        self.api.request.side_effect = [
            dict(isFlowTracked=True, deviceFlowTracked=True, flowFlushIntervalSeconds=60),
            dict(recent=None), dict(recent={'flowSince': 123}), [],
            [dict(registryNamespace='minecraft', registryPath='iron_ingot', quantity=7, itemKey='iron')],
            dict(data=[], windowEnd=123), dict(data=self.rows, windowEnd=456), self.rows,
            *[dict(data=[{'itemKey': 'iron'}], activity={'iron': dict(input=str(n), output='0',
                  inputOperations='1', outputOperations='0')}) for n in (1, 2, 4)],
            dict(activity={'iron': dict(input='7', output='0', inputOperations='3', outputOperations='0')})]
        sleep = patch('qa_api.time.sleep')
        sleep.start()
        self.addCleanup(sleep.stop)

    def test_waits_for_capture_and_reads_all_device_histories_at_one_window_end(self):
        result = exercise(self.api, '/grids/g', Mock(), None, '1.21.1')
        self.assertEqual(self.rows, result['devices'])
        self.api.request.assert_any_call('/grids/g/tracking/devices?minutes=60&until=456')
        self.assertEqual('7', result['total']['input'])
        self.assertEqual('3', result['total']['inputOperations'])
        for device in ('1', '2', '3'):
            self.api.request.assert_any_call(
                '/grids/g/tracking/resources?deviceId=' + device + '&minutes=60&sort=NAME&until=456', envelope=True)

    def test_detects_an_unattributed_provider_even_with_a_correct_inventory(self):
        self.rows[2]['type'] = 'ae2:interface'
        with self.assertRaisesRegex(CheckFailed, 'Expected named ME Pattern Provider'):
            exercise(self.api, '/grids/g', Mock(), None, '1.21.1')

    def test_rejects_swapped_host_amounts_even_when_grid_total_is_correct(self):
        self.rows[0]['input'], self.rows[1]['input'] = '2', '1'
        with self.assertRaisesRegex(CheckFailed, 'Expected 1 accepted iron'):
            exercise(self.api, '/grids/g', Mock(), None, '1.21.1')

    def test_rejects_inconsistent_operation_counts_in_device_history(self):
        self.rows[1]['inputOperations'] = '2'
        with self.assertRaisesRegex(CheckFailed, 'Iron history for device 2'):
            exercise(self.api, '/grids/g', Mock(), None, '1.21.1')
