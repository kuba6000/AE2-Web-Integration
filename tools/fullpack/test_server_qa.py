import gzip
import json
from pathlib import Path
import subprocess
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import MagicMock, patch
import xml.etree.ElementTree as ET
import zipfile

from qa_api import Api, CheckFailed, Network, Recipe
from fixture_legacy import seed_nomi_ticket
from fullpack_lifecycle import owned_slot, reset_game, start_game
from process_containment import ProcessGroup
from run_fullpack import check_world, main, prepare_slot
from server_qa import process_deadline, ready, run_suite, save_world


class ServerTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.slot = self.root / 'runtimes' / 'qa' / 'server'
        self.slot.mkdir(parents=True)
        self.world = self.root / 'save'
        self.world.mkdir()
        (self.world / 'level.dat').write_bytes(b'pristine')
        self.jar = self.root / 'mod.jar'
        with zipfile.ZipFile(self.jar, 'w') as archive:
            archive.writestr('mcmod.info', '[{"modid":"ae2webintegration"}]')
        lock = self.root / 'server.lock.json'
        lock.write_text(json.dumps({'lockVersion': 1, 'manifest': {'version': 1}}))
        self.args = SimpleNamespace(command='survey', role='server', mod_jar=self.jar, icon_generator_jar=None,
                                    profile='qa', world=self.world, cache=self.root / 'objects', content_only=True,
                                    runtime_root=self.root / 'runtimes', runtime={'minecraft': '1.12.2', 'protocol': 340},
                                    lock=lock, port=25585, web_port=23240, standing_orders=False, device_flow=None,
                                    server_timeout=3, stop_timeout=2)

    def test_stock_profile_reports_missing_order_flag_before_preparing_a_world(self):
        self.args.command = 'test'
        self.args.runtime['testScenario'] = 'slabs'
        self.args.world = None
        prepare = MagicMock()
        self.assertEqual(2, run_suite(self.args, self.slot, None, prepare, check_world))
        prepare.assert_not_called()
        error = ET.parse(self.slot / 'TEST-fullpack.xml').find('.//error')
        self.assertIsNotNone(error)
        self.assertIn('--standing-orders', error.get('message'))

    def test_survey_uses_its_own_copy_and_disables_local_bypass_and_orders(self):
        prepare_slot(self.args, self.slot)
        game = self.slot / 'game'
        (game / 'world/level.dat').write_bytes(b'changed')
        self.assertEqual(b'pristine', (self.world / 'level.dat').read_bytes())
        config = (game / 'config/ae2webintegration/config.toml').read_text()
        self.assertIn('allow_no_password_on_localhost = false', config)
        self.assertIn('[standing_orders]\nenabled = false', config)
        self.assertFalse((game / 'config/AE2WirelessTerminals.cfg').exists())

    def test_nomi_ticket_follows_the_spawn_chunk_and_never_replaces_existing_tickets(self):
        level = b'\x03\x00\x06SpawnX' + (-4).to_bytes(4, 'big', signed=True)
        level += b'\x03\x00\x06SpawnZ' + (37).to_bytes(4, 'big')
        (self.world / 'level.dat').write_bytes(gzip.compress(level))
        path = self.world / 'forcedchunks.dat'
        seed_nomi_ticket(self.world)
        saved = path.read_bytes()
        self.assertIn(b'xCoord\xff\xff\xff\xf8', saved)
        self.assertIn(b'zCoord\x00\x00\x00\x28', saved)
        with self.assertRaisesRegex(ValueError, 'existing Forge tickets'):
            seed_nomi_ticket(self.world)
        self.assertEqual(saved, path.read_bytes())

    def test_build_never_accepts_an_existing_world_and_survey_never_guesses_one(self):
        for command, extra, message in [('test', ['--world', str(self.world)], 'Use survey'),
                                        ('survey', [], 'explicit --world')]:
            result = subprocess.run([sys.executable, str(Path(__file__).with_name('run_fullpack.py')), command,
                                     '--runtime-root', str(self.args.runtime_root), '--profile', 'qa',
                                     '--role', 'server', '--mod-jar', str(self.jar), *extra],
                                    capture_output=True, text=True, timeout=10)
            self.assertNotEqual(0, result.returncode)
            self.assertIn(message, result.stderr)

    def test_manual_server_world_survives_matching_qa_slot_names(self):
        root = self.args.runtime_root
        runtime = self.root / 'runtime.json'
        runtime.write_text(json.dumps(dict(self.args.runtime, kind='forge')))
        for profile in ('demo', 'qa-test-demo', 'qa-survey-demo'):
            with owned_slot(root, profile, 'server') as (slot, _):
                (slot / 'game/world').mkdir(parents=True)
                (slot / 'game/world/level.dat').write_bytes(b'manual')

        def reset(args, slot, *_):
            reset_game(slot)
            return 0

        for command, extra in [('test', []), ('survey', ['--world', str(self.world)])]:
            argv = ['run_fullpack.py', command, '--profile', 'demo', '--role', 'server', '--accept-eula',
                    '--runtime-root', str(root), '--cache', str(self.args.cache), '--mod-jar', str(self.jar),
                    '--lock', str(self.args.lock), '--runtime-cache', str(self.root / 'minecraft'),
                    '--java', sys.executable, *extra]
            with patch.object(sys, 'argv', argv), patch('minecraft_runtime.preflight'), \
                    patch('server_qa.run_suite', side_effect=reset) as suite:
                self.assertEqual(0, main())
                self.assertEqual(root / 'demo' / command, suite.call_args.args[1])
        for profile in ('demo', 'qa-test-demo', 'qa-survey-demo'):
            self.assertEqual(b'manual', (root / profile / 'server/game/world/level.dat').read_bytes())

    def test_world_archive_restores_without_sessions_or_web_database(self):
        (self.world / 'ae2webintegration').mkdir()
        (self.world / 'ae2webintegration/grids.sqlite').write_bytes(b'db')
        (self.world / 'session.lock').touch()
        (self.world / 'region').mkdir()
        (self.world / 'region/r.0.0.mca').write_bytes(b'blocks')
        fixture = self.root / 'fixtures' / 'base.zip'
        save_world(self.world, fixture, Recipe('input', 8, 'output', 4, 1))
        check_world(fixture, self.args.runtime_root)
        self.args.world = fixture
        prepare_slot(self.args, self.slot)
        game = self.slot / 'game/world'
        self.assertEqual(b'blocks', (game / 'region/r.0.0.mca').read_bytes())
        self.assertFalse((game / 'session.lock').exists())
        self.assertFalse((game / 'ae2webintegration').exists())

    def test_forge_status_is_probed_only_after_the_mod_binds_http(self):
        log = self.slot / 'test.log'
        log.touch()
        process = MagicMock()
        process.poll.return_value = None
        with patch('server_qa.socket.create_connection', side_effect=[ConnectionRefusedError(), MagicMock()]), \
                patch('server_qa.time.sleep'), patch('server_qa.status_ready', return_value=True) as probe:
            ready(process, self.args, log)
        probe.assert_called_once()

    def test_stalled_console_respects_process_deadline(self):
        with ProcessGroup() as group:
            process = start_game(group, [sys.executable, '-c', 'import time; time.sleep(20)'], self.slot, None)
            with process, self.assertRaisesRegex(TimeoutError, 'process deadline'):
                with process_deadline(process, group, 0.3):
                    process.stdin.write('x' * 1024 * 1024)
                    process.stdin.flush()
                    process.wait()
            self.assertIsNotNone(process.poll())

    def test_restore_failure_discards_candidate_and_uses_same_jar_for_both_launches(self):
        self.args.command = 'test'
        self.args.world = None
        original = self.jar.read_bytes()
        copies = []

        def prepare(args, slot):
            copies.append(args.mod_jar.read_bytes())
            self.jar.write_bytes(b'changed during build')
            return {}

        def build(args, slot, lease, plan, report, candidate):
            save_world(self.world, candidate, Recipe('input', 8, 'output', 4, 1))

        with patch('server_qa.build_fixture', side_effect=build), patch('server_qa.server') as start, \
                patch('server_qa.qa_processing.discover', side_effect=CheckFailed('missing grid')):
            start.return_value.__enter__.return_value = (None, None)
            self.assertEqual(1, run_suite(self.args, self.slot, None, prepare, check_world))
        self.assertEqual([original, original], copies)
        self.assertFalse(list(self.root.rglob('*.zip')))
        self.assertIsNotNone(ET.parse(self.slot / 'TEST-fullpack.xml').find('.//failure'))

    def test_exit_zero_before_readiness_is_an_error_and_cannot_publish_a_world(self):
        self.args.command = 'test'
        self.args.world = None
        def prepare(args, slot):
            prepare_slot(args, slot)
            return {'command': [sys.executable, '-c', 'pass']}
        with patch('server_qa.status_ready', return_value=False):
            self.assertEqual(2, run_suite(self.args, self.slot, None, prepare, check_world))
        self.assertFalse((self.root / 'fixtures').exists())
        self.assertEqual('error', json.loads((self.slot / 'result.json').read_text())['status'])
        self.assertIsNotNone(ET.parse(self.slot / 'TEST-fullpack.xml').find('.//error'))


class ScenarioTests(unittest.TestCase):
    def test_matching_http_code_with_wrong_reason_does_not_count_as_coverage(self):
        api = Api(23240)
        with patch('qa_api.http.client.HTTPConnection') as connect:
            response = connect.return_value.getresponse.return_value
            response.status = 409
            response.read.return_value = b'{"status":"UNRELATED_ERROR"}'
            with self.assertRaisesRegex(CheckFailed, 'UNRELATED_ERROR'):
                api.request('/grids/a/cpus/b/pause', {}, expected=409, api_status='CPU_PAUSE_UNSUPPORTED')
        self.assertFalse(api.operations)

    def test_empty_survey_cannot_pass_and_only_queries_inventory_and_cpus(self):
        api = Api(23240)
        with patch.object(api, 'request', side_effect=[[], [{'key': 'main'}],
                                                       {'a': {'isBusy': True}}, [{'craftable': False}]]) as request:
            with patch('qa_api.time.sleep'):
                self.assertEqual([{'key': 'main', 'busy': 1, 'cpus': 1, 'resourceTypes': 1, 'craftable': 0}],
                                 api.survey())
        self.assertEqual(['/grids', '/grids', '/grids/main/cpus', '/grids/main/items'],
                         [call.args[0] for call in request.call_args_list])
        self.assertTrue(all(len(call.args) == 1 for call in request.call_args_list))

    def test_plan_with_missing_ingredients_is_not_submitted(self):
        api = Api(23240)
        with patch.object(api, 'request', side_effect=[{'jobId': 7},
                                                       {'isDone': True, 'isSimulating': True}]):
            with self.assertRaisesRegex(CheckFailed, 'missing ingredients'):
                Network(api, Recipe('input', 8, 'output', 4, 1), '/grids/main').craft('key')
