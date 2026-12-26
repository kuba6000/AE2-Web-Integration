from pathlib import Path
import unittest
from unittest.mock import Mock, patch

from fixture_modern import fixture
from qa_advanced import PLACE_CORE, Quantum, _check_cancellation, _check_capacity, _check_smelt
from qa_api import CheckFailed
from qa_processing import discover


def cpu(name, size, busy=False):
    return {'name': name, 'availableStorage': size, 'isBusy': busy, 'acceptsPlayerJobs': not busy}


class AdvancedTests(unittest.TestCase):
    def test_core_fits_the_existing_fixture_above_the_furnace_energy_cell(self):
        baseline, *_ = fixture('1.21.1', Path('.'))
        blocks = {}
        for line in baseline:
            if line.startswith('setblock '):
                _, x, y, z, block = line.split(maxsplit=4)
                blocks[int(x), int(y), int(z)] = block

        _, x, y, z, _, mode = PLACE_CORE.split()
        x, y, z = int(x), int(y), int(z)
        self.assertEqual(mode, 'keep')
        self.assertNotIn((x, y, z), blocks)
        self.assertEqual(blocks[x, y - 1, z], 'ae2:energy_cell')
        self.assertIn('customName:"Smelter"', blocks[x + 1, y - 1, z])

    def test_discovery_requires_capacity_on_the_right_cpu_after_restart(self):
        api = Mock()
        grids = [{'key': key} for key in ('b', 'a', 'c')]
        furnace = {'f': cpu('Forge', 4096), 'g': cpu('Forge', 16384), 'q': cpu('Quantum', 65536)}
        swapped = dict(furnace, g=cpu('Forge', 65536), q=cpu('Quantum', 16384))
        snapshots = iter([swapped, furnace])
        others = {'/grids': grids, '/grids/a/cpus': {'a': cpu('Assembly', 1024)},
                  '/grids/c/cpus': {'c': cpu('Hydro', 16384)}}
        api.request.side_effect = lambda path: next(snapshots) if path == '/grids/b/cpus' else others[path]
        with patch('qa_api.time.sleep') as wait:
            self.assertEqual(discover(api, 65536)['furnace'], '/grids/b')
        wait.assert_called_once()

    def test_capacity_is_conserved_on_the_same_slot_and_distinct_busy_keys(self):
        core = Quantum('/grids/b', frozenset({'f', 'g'}), 'slot', 100, 'held', 'diamond')
        jobs = {'held', 'smelt'}
        current = {'f': cpu('Forge', 4096), 'g': cpu('Forge', 16384), 'slot': cpu('Quantum', 70),
                   'held': cpu('Quantum', 10, True), 'smelt': cpu('Quantum', 20, True)}
        _check_capacity(current, core, jobs)
        for change in (dict(slot=cpu('Quantum', 100)), dict(smelt=cpu('Quantum', 20)),
                       dict(held=cpu('Forge', 10, True)), dict(ghost=cpu('Quantum', 0))):
            with self.subTest(change=change), self.assertRaises(CheckFailed):
                _check_capacity(current | change, core, jobs)
        current['replacement'] = current.pop('slot')
        with self.assertRaises(CheckFailed):
            _check_capacity(current, core, jobs)

    def test_earlier_smelt_cannot_mask_wrong_order_attribution(self):
        api = Mock()
        job = {'id': 'old', 'finalOutput': {'itemKey': 'stone', 'quantity': 1}, 'wasCancelled': False}
        detail = {'items': [{'itemKey': 'stone', 'craftedTotal': 1, 'providers': ['Smelter']}],
                  'requesters': [{'source': 'STANDING_ORDER', 'orderKey': 'wrong'}]}
        api.request.side_effect = [[job], [job, dict(job, id='new')], detail]
        with patch('qa_api.time.sleep'), self.assertRaisesRegex(CheckFailed, 'requester'):
            _check_smelt(api, '/history', {'old'}, 'stone', 'expected')
        api.request.assert_called_with('/history/new')

    def test_cancelled_work_is_checked_against_real_inventory(self):
        core = Quantum('/grids/b', frozenset({'f', 'g'}), 'slot', 100, 'held', 'diamond')
        job = {'id': 'job', 'finalOutput': {'itemKey': 'diamond'}, 'wasCancelled': True}
        detail = {'items': [{'itemKey': 'diamond', 'craftedTotal': 1, 'providers': ['Hold']}],
                  'requesters': [{'source': 'WEB'}]}
        diamond = {'registryNamespace': 'minecraft', 'registryPath': 'diamond', 'quantity': 0}
        api = Mock()
        api.request.side_effect = [[job], detail, [diamond], [job], detail, [dict(diamond, quantity=1)]]
        with patch('qa_advanced.status') as warning:
            evidence = _check_cancellation(api, core, set(), 'smelt', False)
        warning.assert_called_once()
        self.assertEqual((evidence['craftedTotal'], evidence['actual']), (1, 0))
        with self.assertRaisesRegex(CheckFailed, 'Hold returned a diamond'):
            _check_cancellation(api, core, set(), 'smelt', False)
