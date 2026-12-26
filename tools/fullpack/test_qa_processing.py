from io import BytesIO
import json
import unittest
from unittest.mock import Mock, patch

from qa_api import CheckFailed
from qa_processing import Stream, check_furnace, discover


ITEMS = {'stone': {'itemKey': 'output'}, 'cobblestone': {'itemKey': 'input'}}


def delta(revision, key, quantity, generation='a'):
    data = {'view': {'generation': generation, 'revision': str(revision)}, 'removed': [], 'definitions': [],
            'updates': [{'itemKey': key, 'quantity': quantity}]}
    return f'event: delta\ndata: {json.dumps(data)}\n\n'.encode()


def stream(frames):
    return Stream(BytesIO(frames), {'data': [], 'view': {'generation': 'a', 'revision': '7'}})


class ProcessingTests(unittest.TestCase):
    def test_controller_order_is_irrelevant_but_duplicated_names_must_have_two_keys(self):
        api = Mock()
        def cpu(name, size):
            return {'name': name, 'availableStorage': size, 'isBusy': False}

        grids = [{'key': key} for key in ('c', 'b', 'a')]
        hydro = {'z': cpu('Hydro', 16384)}
        first = {'f': cpu('Forge', 4096)}
        both = dict(first, g=cpu('Forge', 16384))
        api.request.side_effect = [grids, hydro, first, grids, hydro, both, {'a': cpu('Assembly', 1024)}]
        with patch('qa_api.time.sleep') as wait:
            self.assertEqual({'assembly': '/grids/a', 'furnace': '/grids/b', 'fluids': '/grids/c'}, discover(api))
        wait.assert_called_once()

    def test_cpu_start_can_refresh_in_place_or_invalidate_the_view(self):
        for event in [b'event: invalidate\ndata: {}\n\n',
                      b'event: delta\ndata: {"view":{"generation":"a","revision":"8"},"cpu":{"isBusy":true}}\n\n']:
            stream(event).wait('CPU started', 'start')
        with self.assertRaises(CheckFailed):
            stream(delta(8, 'input', 31)).wait('CPU started', 'start')

    def test_furnace_requires_both_absolute_amounts_across_revisions(self):
        consumed = delta(8, 'input', 31)
        output = delta(12, 'output', 1)
        check_furnace(stream(consumed + b'event: heartbeat\ndata: {}\n\n' + output), ITEMS)
        for incomplete in [output, consumed, consumed + delta(10, 'input', 30) + output]:
            with self.assertRaisesRegex(CheckFailed, 'Stream ended'):
                check_furnace(stream(incomplete), ITEMS)

    def test_stale_or_replaced_stream_cannot_supply_the_missing_output(self):
        for invalid in [delta(8, 'output', 1), delta(9, 'output', 1, generation='b'),
                        b'event: reset\ndata: {}\n\n']:
            with self.assertRaises(CheckFailed):
                check_furnace(stream(delta(8, 'input', 31) + invalid), ITEMS)

    def test_delta_before_ready_is_a_protocol_failure(self):
        with self.assertRaisesRegex(CheckFailed, 'Unexpected SSE delta'):
            stream(delta(8, 'output', 1)).wait('readiness', 'ready')
