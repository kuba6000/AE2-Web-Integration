import unittest
from unittest.mock import Mock, patch

from qa_api import CheckFailed
from qa_endpoints import _group, _pins, _server_settings, _tracking, after_craft


class EndpointTests(unittest.TestCase):
    def test_theme_fallback_failure_still_restores_original_settings_with_new_revision(self):
        api = Mock()
        settings = {'general': {'defaultTheme': 'builtin:default', 'checkForUpdates': False},
                    'telemetry': {'enabled': False}, 'ntfy': {'host': ''}, 'discord': {}}
        active = {'revision': 'first', 'settings': settings,
                  'readOnly': {'adminPasswordConfigured': True, 'allowNoPasswordOnLocalhost': False,
                               'discordWebhookConfigured': False}}

        def request(path, body=None, expected=None, api_status=None):
            if path == '/themes':
                return {'defaultTheme': 'server:unknown', 'themes': []}
            if body is not None:
                if body['revision'] != active['revision']:
                    self.assertEqual(409, expected)
                    self.assertEqual('CONFIG_CHANGED', api_status)
                    return
                active.update(revision=active['revision'] + '1', settings=body['settings'])
            return active.copy()

        api.request.side_effect = request
        with self.assertRaisesRegex(CheckFailed, 'theme'):
            _server_settings(api)
        self.assertEqual('first11', active['revision'])
        self.assertEqual('builtin:default', active['settings']['general']['defaultTheme'])

    def test_pin_scenario_refuses_to_delete_an_existing_pin(self):
        api = Mock()
        api.request.return_value = {'data': [{'itemKey': 'product'}]}
        with self.assertRaisesRegex(CheckFailed, 'pin'):
            _pins(api, '/grids/main', 'product')
        self.assertEqual(1, api.request.call_count)

    def test_equal_quantity_for_another_resource_is_not_a_stock_readback(self):
        api = Mock()
        original = dict(name='', isStorageTracked=False, isFlowTracked=False, stockSampleIntervalSeconds=300,
                        limits={'stockSampleIntervalSeconds': {'min': 60}})
        saved = dict(original, name='Fullpack QA', isStorageTracked=True, isFlowTracked=True,
                     stockSampleIntervalSeconds=60, isTracked=True, trackMachineCrafting=True)
        history = {'enabled': True, 'points': [{'kind': 'STOCK', 'resource': {'itemKey': 'other', 'quantity': '8'}}]}
        api.request.side_effect = [original, None, original, saved, saved, [{'itemKey': 'raw', 'quantity': 8}],
                                   history, original]
        with self.assertRaisesRegex(CheckFailed, 'inventory'):
            _tracking(api, '/grids/main')

    def test_group_deletion_must_keep_the_pin(self):
        api = Mock()
        group = {'groupKey': 'group', 'name': 'QA', 'ordinal': 0}
        assigned = {'groups': [dict(group, name='Renamed')], 'data': [{'homeGroupKey': 'group'}]}
        api.request.side_effect = [[], {'groups': [group]}, None, [], [], assigned, [], {'groups': [], 'data': []}]
        with self.assertRaisesRegex(CheckFailed, 'preserve'):
            _group(api, '/resource-pins/pin')

    def test_history_waits_for_a_completed_web_job_and_checks_its_own_detail(self):
        api = Mock()
        entry = {'id': '31', 'timeStarted': 12, 'timeDone': 45, 'wasCancelled': False,
                 'requesters': [{'source': 'WEB'}], 'finalOutput': {'itemKey': 'product', 'quantity': 1}}
        earlier = [dict(entry, id=key, requesters=[{'source': 'STANDING_ORDER'}]) for key in ('29', '30')]
        detail = dict(entry, items=[{'itemKey': 'product', 'craftedTotal': 1}])
        del detail['id']
        api.request.side_effect = [earlier, [*earlier, entry], detail, [entry['finalOutput']]]
        with patch('qa_api.time.sleep'):
            self.assertEqual(1, after_craft(api, '/grids/main', 'product', 1, 2)['quantity'])
        self.assertIn('/grids/main/crafting-history/31', [call.args[0].split('?')[0]
                                                         for call in api.request.call_args_list])

        api.request.side_effect = [[entry], dict(detail, wasCancelled=True)]
        with self.assertRaisesRegex(CheckFailed, 'detail'):
            after_craft(api, '/grids/main', 'product', 1, 0)

        api.request.side_effect = [[entry, entry]]
        with self.assertRaisesRegex(CheckFailed, 'Unexpected assembly history'):
            after_craft(api, '/grids/main', 'product', 1, 0)
