"""Headless fullpack lifecycle. Keep the instance lease across restarts and publication."""
from contextlib import contextmanager, ExitStack
from copy import copy
from dataclasses import asdict
import json
import os
from pathlib import Path
import secrets
import shutil
import signal
import socket
import subprocess
import tempfile
import threading
import time
import xml.etree.ElementTree as ET
import zipfile

from fullpack import digest, disjoint, write_json
from fullpack_lifecycle import reject_links, start_game, stop_process
from process_containment import ProcessGroup
from progress import Activity, status
from qa_api import Api, CheckFailed, Network, Recipe, until
from server_readiness import status_ready
import qa_advanced
import qa_device_flow
import qa_endpoints
import qa_orders
import qa_processing


class Report:
    def __init__(self, slot, args):
        self.slot = slot
        self.start = time.monotonic()
        self.data = {'suite': args.command, 'minecraft': args.runtime['minecraft'],
                     'standingOrders': args.standing_orders, 'steps': []}

    @contextmanager
    def step(self, label):
        start = time.monotonic()
        step = {'name': label}
        self.data['steps'].append(step)
        try:
            with Activity(label):
                yield
            step['status'] = 'passed'
        except BaseException as error:
            step['status'] = 'failure' if isinstance(error, CheckFailed) else 'error'
            step['message'] = str(error) or type(error).__name__
            raise
        finally:
            step['seconds'] = round(time.monotonic() - start, 3)

    def write(self, outcome):
        self.data.update(status=outcome, seconds=round(time.monotonic() - self.start, 3))
        write_json(self.slot / 'result.json', self.data)
        steps = self.data['steps']
        suite = ET.Element('testsuite', name='fullpack', tests=str(len(steps)), time=str(self.data['seconds']),
                           failures=str(sum(s['status'] == 'failure' for s in steps)),
                           errors=str(sum(s['status'] == 'error' for s in steps)))
        for step in steps:
            case = ET.SubElement(suite, 'testcase', classname=self.data['minecraft'],
                                 name=step['name'], time=str(step['seconds']))
            if step['status'] != 'passed':
                ET.SubElement(case, step['status'], message=step['message'])
        ET.ElementTree(suite).write(self.slot / 'TEST-fullpack.xml', encoding='utf-8', xml_declaration=True)
        status(f'Fullpack {outcome}: {self.slot / "result.json"}')


def ready(process, args, log):
    deadline = time.monotonic() + args.server_timeout
    with log.open('rb') as output:
        while time.monotonic() < deadline:
            if process.poll() is not None:
                raise RuntimeError(f'Server exited during startup ({process.returncode}). See {log}')
            if b'/fml confirm' in output.read().lower():
                raise RuntimeError(f'Forge requires a world conversion decision. See {log}')
            try:
                # The mod binds HTTP on ServerStarted. Earlier status probes can trip
                # a pack's connection throttle while Forge still rejects handshakes.
                with socket.create_connection(('127.0.0.1', args.web_port), timeout=1):
                    if status_ready('127.0.0.1', args.port, deadline, args.runtime['protocol']):
                        return
            except (OSError, ValueError, IndexError):
                pass
            time.sleep(1)
    raise TimeoutError(f'Server did not become ready. See {log}')


@contextmanager
def process_deadline(process, group, seconds):
    """Enforce an outer deadline even if Minecraft stops draining its console pipe."""
    expired = threading.Event()

    def terminate():
        if process.poll() is None:
            expired.set()
            if os.name == 'nt':
                group.close()
            else:
                try:
                    os.killpg(process.pid, signal.SIGKILL)
                except ProcessLookupError:
                    pass

    timer = threading.Timer(seconds, terminate)
    timer.start()
    try:
        yield
    finally:
        timer.cancel()
        timer.join()
        if expired.is_set():
            raise TimeoutError(f'Server exceeded its {seconds:g}s process deadline')


@contextmanager
def server(args, slot, lease_fd, plan, name, report):
    try:
        import tomllib
    except ImportError:
        import tomli as tomllib
    game = slot / 'game'
    log = slot / (name + '.log')
    api = Api(args.web_port)
    limit = getattr(args, 'max_seconds', None) or args.server_timeout + 600 + args.stop_timeout
    with ProcessGroup() as group, log.open('wb') as output, ExitStack() as deadline:
        process = None
        try:
            with report.step(name + ' startup and authentication'):
                config = tomllib.loads((game / 'config/ae2webintegration/config.toml').read_text(encoding='utf-8'))
                if args.port == args.web_port:
                    raise ValueError('Game and web ports must differ')
                for port in (args.port, args.web_port):
                    with socket.socket() as check:
                        if os.name != 'nt':
                            check.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
                        check.bind(('127.0.0.1', port))
                process = start_game(group, plan['command'], game, lease_fd, stdout=output, stderr=subprocess.STDOUT)
                deadline.enter_context(process_deadline(process, group, limit))
                process.stdin.reconfigure(newline='\n')
                ready(process, args, log)
                api.login(config['general']['password'])
            yield api, process
            with report.step(name + ' logout and clean stop'):
                api.logout()
                if process.poll() is not None:
                    raise RuntimeError(f'Unexpected server exit. See {log}')
                process.stdin.write('stop\n')
                process.stdin.flush()
                if process.wait(timeout=args.stop_timeout) != 0:
                    raise RuntimeError(f'Unclean server shutdown. See {log}')
        finally:
            report.data['operations'] = sorted(set(report.data.get('operations', [])) | api.operations)
            if process is not None:
                stop_process(process, 'server', args.stop_timeout, group)
                process.stdin.close()


def save_world(world, archive, recipe):
    if not (world / 'level.dat').is_file():
        raise ValueError('Missing level.dat after server stop')
    archive.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(dir=archive.parent, delete=False) as stream:
        temporary = Path(stream.name)
    try:
        with zipfile.ZipFile(temporary, 'w', compression=zipfile.ZIP_DEFLATED, compresslevel=1) as output:
            output.comment = json.dumps(asdict(recipe)).encode()
            for path in world.rglob('*'):
                reject_links(path)
                relative = path.relative_to(world)
                # Re-discover the grid on restore, including on JARs with a different database version.
                if relative.parts[0] in ('session.lock', 'ae2webintegration'):
                    continue
                if path.is_file():
                    output.write(path, relative.as_posix())
        temporary.replace(archive)
    finally:
        temporary.unlink(missing_ok=True)


def place(process, commands, log):
    def send(command):
        process.stdin.write(command + '\n')
        process.stdin.flush()

    for command in commands:
        send(command)
        if command.startswith('forceload add '):
            # A force-load ticket can take several ticks to make the chunk available.
            marker = 'fullpack-ready-' + secrets.token_hex(8)
            with log.open('rb') as console:
                console.seek(0, 2)
                def chunk_ready():
                    if marker.encode() in console.read():
                        return True
                    send('execute if loaded 8 73 8 run say ' + marker)
                until('fixture chunk', chunk_ready)


def build_fixture(args, slot, lease_fd, plan, report, archive):
    world = slot / 'game/world'
    with server(args, slot, lease_fd, plan, 'builder', report) as (api, process):
        with report.step('Build three grids and verify patterns, stock and four idle CPUs'):
            version = args.runtime['minecraft']
            if version in ('1.7.10', '1.12.2'):
                from fixture_legacy import fixture
                process.stdin.write('save-all\n')
                process.stdin.flush()
                until('legacy spawn and registry data', (world / 'level.dat').is_file)
            else:
                from fixture_modern import fixture
            commands, *expected = fixture(version, world)
            recipe = Recipe(*expected)
            place(process, commands, slot / 'builder.log')
            paths = qa_processing.discover(api)
            Network(api, recipe, paths['assembly']).inventory(0)
            qa_processing.check_baseline(api, paths)
    with report.step('Archive stopped world'):
        if version == '1.12.2':
            from fixture_legacy import seed_nomi_ticket
            seed_nomi_ticket(world)
        save_world(world, archive, recipe)


def run_checks(args, slot, lease_fd, prepare, check_world, report, staging):
    slabs = args.command == 'test' and args.runtime.get('testScenario') == 'slabs'
    with report.step('Prepare pinned server'):
        if slabs and args.device_flow:
            raise ValueError('Device flow checks require the three-grid fullpack fixture')
        if slabs and not args.standing_orders:
            raise ValueError('The stock slab scenario requires --standing-orders and a Standing Orders build')
        args = copy(args)
        args.mod_jar = Path(shutil.copyfile(args.mod_jar, staging / 'mod.jar'))
        report.data.update(lockSha256=digest(args.lock), modSha256=digest(args.mod_jar))
        if args.command == 'test' and not slabs:
            archive = args.runtime_root.absolute().parent / 'fixtures' / ('qa-test-' + args.profile) / (
                'network-v2-' + report.data['lockSha256'][:16] + '.zip')
            disjoint(archive, args.runtime_root)
            reject_links(archive)
            report.data['fixture'] = str(archive)
            if archive.is_file():
                check_world(archive, args.runtime_root)
                args.world = archive
        plan = prepare(args, slot)
    if args.command == 'survey':
        with server(args, slot, lease_fd, plan, 'survey', report) as (api, _):
            with report.step('Read loaded networks on world copy'):
                report.data['grids'] = api.survey()
        return

    if slabs:
        import qa_chain
        with server(args, slot, lease_fd, plan, 'test', report) as (api, process):
            with report.step('Discard the plan preview and verify a three-stage automatic order'):
                report.data['chain'] = qa_chain.exercise(api, process, slot / 'game/world', slot / 'test.log')
        return

    if args.world is None:
        candidate = staging / 'network.zip'
        build_fixture(args, slot, lease_fd, plan, report, candidate)
        with report.step('Restore isolated copy of the new world'):
            check_world(candidate, slot / 'game')
            args.world = candidate
            plan = prepare(args, slot)
    with report.step('Read fixture expectations'):
        report.data['worldSha256'] = digest(args.world)
        with zipfile.ZipFile(args.world) as source:
            recipe = Recipe(**json.loads(source.comment))
        report.data['recipe'] = asdict(recipe)
        if args.device_flow and args.runtime['minecraft'] == '1.7.10':
            from fixture_legacy import seed_gtnh_export_bus
            seed_gtnh_export_bus(slot / 'game/world')
    with server(args, slot, lease_fd, plan, 'test', report) as (api, process):
        with report.step('Verify all three restored networks'):
            paths = qa_processing.discover(api)
            grid = Network(api, recipe, paths['assembly'])
            product = grid.inventory(0)
            qa_processing.check_baseline(api, paths)
            if args.world != archive:
                archive.parent.mkdir(parents=True, exist_ok=True)
                args.world.replace(archive)
        if args.device_flow != 'only':
            with report.step('Check admin, settings, pins, icons and stock history'):
                report.data['endpoints'] = qa_endpoints.exercise(api, grid.path, product)
            with report.step('Smelt stone, observe both streams, check missing inputs and cancel a stalled job'):
                report.data['processing'] = qa_processing.exercise(api, paths['furnace'])
                api.operations.update(report.data['processing']['sse'])
            with report.step('Fill water and lava buckets and verify the untouched assembly grid'):
                report.data['fluids'] = qa_processing.bottle(api, paths['fluids'], args.runtime['minecraft'])
                grid.inventory(0)
        if args.device_flow:
            with report.step('Verify Hydro iron imports and apple exports in both tracking views'):
                report.data['deviceFlow'] = qa_device_flow.exercise(
                    api, paths, process, slot / 'game/world', args.runtime['minecraft'])
            if args.device_flow == 'only':
                return
        if args.standing_orders:
            with report.step('Keep stocked, request a refresh and check for duplicate crafts'):
                order = grid.order(product)
            with report.step('Block on missing gold, supply it and queue a second order on the selected CPU'):
                pending = qa_orders.start(api, paths['furnace'], process, slot / 'game/world', args.runtime['minecraft'])
        else:
            with report.step('Plan, submit and verify inventory and idle CPU'):
                grid.craft(product)
                report.data['history'] = qa_endpoints.after_craft(api, grid.path, product, recipe.produced, 0)
        quantum = None
        if args.runtime.get('testScenario') == 'advanced_ae':
            with report.step('Place a Quantum Core and dispatch a held job to its free slot'):
                place(process, [qa_advanced.PLACE_CORE], slot / 'test.log')
                quantum = qa_advanced.start(api, paths['furnace'])
            if not args.standing_orders:
                with report.step('Run two manual Advanced AE jobs and release their virtual CPUs'):
                    report.data['advancedAE'] = qa_advanced.finish(api, quantum, False)
    if args.standing_orders:
        with server(args, slot, lease_fd, plan, 'restart', report) as (api, _):
            with report.step('Recover the running craft and release its CPU to the waiting order'):
                report.data['contention'] = qa_orders.resume(api, pending)
            if quantum:
                with report.step('Restore the virtual CPU and run a concurrent Quantum standing order'):
                    report.data['advancedAE'] = qa_advanced.finish(api, quantum, True)
            with report.step('Verify saved order and unchanged stock after restart'):
                restored = qa_processing.discover(api, quantum.capacity if quantum else None)
                grid = Network(api, recipe, restored['assembly'])
                grid.order_idle(order, 0)
                product = grid.inventory(1)
            with report.step('Raise the target, require a second automatic batch, disable and delete'):
                grid.resume_order(order, product)
            with report.step('Plan, submit and verify a third batch and its history'):
                grid.craft(product, 3)
                report.data['history'] = qa_endpoints.after_craft(api, grid.path, product, recipe.produced, 2)


def run_suite(args, slot, lease_fd, prepare, check_world):
    report = Report(slot, args)
    for name in ('result.json', 'TEST-fullpack.xml', 'builder.log', 'survey.log', 'test.log', 'restart.log'):
        reject_links(slot / name)
    (slot / 'TEST-fullpack.xml').unlink(missing_ok=True)
    write_json(slot / 'result.json', {'status': 'running'})
    def interrupt(*_):
        raise KeyboardInterrupt
    previous = signal.signal(signal.SIGTERM, interrupt)
    outcome = 'error'
    try:
        with tempfile.TemporaryDirectory(dir=slot) as staging:
            run_checks(args, slot, lease_fd, prepare, check_world, report, Path(staging))
        outcome = 'passed'
        return 0
    except CheckFailed as error:
        status(error)
        outcome = 'failure'
        return 1
    except Exception as error:
        status(error)
        return 2
    finally:
        signal.signal(signal.SIGTERM, previous)
        report.write(outcome)
