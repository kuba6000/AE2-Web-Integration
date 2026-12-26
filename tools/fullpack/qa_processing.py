"""Network B has a furnace, an intentionally stalled chest and two CPUs named Forge."""
from contextlib import closing, contextmanager
import http.client
import json
import time
from urllib.parse import urlencode

from qa_api import CheckFailed, require, until


class Stream:
    def __init__(self, response, snapshot):
        self.response = response
        self.data = snapshot['data']
        self.view = snapshot['view']

    def frame(self, label):
        # LiveStreams emits one event line and one compact JSON line per frame.
        try:
            name = self.response.readline(128)
            require(name.startswith(b'event: '), f'Stream ended or malformed while waiting for {label}')
            data = self.response.readline(4 * 1024 * 1024)
            require(data.startswith(b'data: ') and data.endswith(b'\n') and self.response.readline(3) in (b'\n', b'\r\n'),
                    f'Invalid SSE frame while waiting for {label}')
            return name[7:].strip().decode(), json.loads(data[6:])
        except (OSError, http.client.IncompleteRead, ValueError) as error:
            raise CheckFailed(f'Failed to read SSE while waiting for {label}') from error

    def wait(self, label, event, matches=None):
        deadline = time.monotonic() + 60
        while time.monotonic() < deadline:
            name, delta = self.frame(label)
            if name == 'heartbeat':
                continue
            if name == 'delta':
                view = delta['view']
                require(view['generation'] == self.view['generation']
                        and int(view['revision']) > int(self.view['revision']), f'Stale SSE delta for {label}')
                self.view = view
                if event == 'invalidate' or (matches and not matches(delta)):
                    continue
            # Some adapters retain the CPU stream when a job starts. Others require a new snapshot.
            if name == 'invalidate' and event == 'start':
                return
            if name == 'delta' and event == 'start':
                if delta.get('cpu') and delta['cpu']['isBusy']:
                    return
                continue
            require(name == event, f'Unexpected SSE {name} while waiting for {label}')
            return
        raise CheckFailed('Timed out waiting for ' + label)


@contextmanager
def live(api, path):
    snapshot = api.request(path + '?live=true', envelope=True)
    events = path + '/events?' + urlencode({'subscription': snapshot['subscription']})
    headers = {'Authorization': 'Bearer ' + api.token, 'Accept': 'text/event-stream'}
    with closing(http.client.HTTPConnection('127.0.0.1', api.port, timeout=20)) as client:
        client.request('GET', '/api' + events, headers=headers)
        with client.getresponse() as response:
            require(response.status == 200 and response.headers.get_content_type() == 'text/event-stream',
                    f'Expected SSE for {path}, got HTTP {response.status}')
            stream = Stream(response, snapshot)
            stream.wait('stream readiness', 'ready')
            api.request(events, method='POST')
            yield stream


def resources(rows):
    return {row['registryPath']: row for row in rows if row['registryNamespace'] == 'minecraft'}


def discover(api, quantum_capacity=None):
    """Controller IDs and enumeration order can change when a fresh world is loaded."""
    furnace = (('Forge', 4096), ('Forge', 16384))
    if quantum_capacity is not None:
        furnace += (('Quantum', quantum_capacity),)
    expected = {(('Assembly', 1024),): 'assembly', furnace: 'furnace', (('Hydro', 16384),): 'fluids'}

    def online():
        grids = api.request('/grids')
        if len(grids) != 3:
            return
        paths = {}
        for grid in grids:
            path = '/grids/' + grid['key']
            cpus = api.request(path + '/cpus')
            role = expected.get(tuple(sorted((c['name'] or '', c['availableStorage']) for c in cpus.values())))
            if not role or role in paths or any(cpu['isBusy'] for cpu in cpus.values()):
                return
            paths[role] = path
        return paths

    return until(f'three isolated grids with idle Assembly, {furnace} and Hydro CPUs', online)


def stock(api, path, expected, craftable):
    def correct():
        rows = api.request(path + '/items')
        items = resources(rows)
        if len(rows) == len(expected) and all(
                name in items and items[name]['quantity'] == amount and items[name]['itemKey']
                and items[name]['craftable'] == (name in craftable) for name, amount in expected.items()):
            return items
    return until(f'isolated stock {expected} on {path}', correct)


def furnace_stock(api, path):
    return stock(api, path, {'cobblestone': 32, 'iron_ingot': 8, 'stone': 0, 'diamond': 0, 'emerald': 0},
                 {'stone', 'diamond', 'emerald'})


def check_baseline(api, paths):
    furnace_stock(api, paths['furnace'])
    fluid_stock(api, paths['fluids'], 0, 0)


def fluid_stock(api, path, filled, drained):
    amounts = {'bucket': 8 - filled, 'water': 16000 - 1000 * (drained >= 1), 'lava': 8000 - 1000 * (drained == 2),
               'water_bucket': int(filled >= 1), 'lava_bucket': int(filled == 2)}
    return stock(api, path, amounts, {'water_bucket', 'lava_bucket'})


def bottle(api, path, version):
    # Nomi lacks AE2FC. Its tanks start with finite stock, separate from the fluid cell.
    from_cell = version != '1.12.2'
    items = fluid_stock(api, path, 0, 0)
    for index, fluid in enumerate(('water', 'lava'), start=1):
        target, ingredients = plan(api, path, items[fluid + '_bucket'], 'bucket')
        if from_cell:
            require(ingredients[fluid]['stored'] == 1000, f'Expected one bucket of {fluid} from ME storage')
        else:
            require(fluid not in ingredients, 'Expected empty bucket processing at a prefilled tank')
        api.request(target + '/submit', {})
        items = fluid_stock(api, path, index, index if from_cell else 0)
        def idle():
            cpus = api.request(path + '/cpus')
            return len(cpus) == 1 and not next(iter(cpus.values()))['isBusy']
        until('idle Hydro CPU', idle)
    return {'waterBucket': 1, 'lavaBucket': 1, 'source': 'ME' if from_cell else 'prefilled tanks',
            'remainingMB': {fluid: items[fluid]['quantity'] for fluid in ('water', 'lava')}}


def plan(api, path, product, ingredient, missing=False):
    plans = path + '/crafting-plans'
    job = api.request(plans, {'itemKey': product['itemKey'], 'quantity': 1})
    target = plans + '/' + str(job['jobId'])

    def calculated():
        result = api.request(target)
        return result if result['isDone'] else None

    result = until('calculation for ' + product['registryPath'], calculated)
    output = result['finalOutput']
    ingredients = resources(result['plan'])
    raw = ingredients.get(ingredient)
    require(output['itemKey'] == product['itemKey'] and output['quantity'] == 1
            and result['isSimulating'] == missing and raw and raw['missing' if missing else 'stored'] == 1,
            f'Expected one {"missing" if missing else "stored"} {ingredient} in {product["registryPath"]} plan')
    return target, ingredients


def furnace_tree(api, target):
    def prepared():
        tree = api.request(target + '/tree')
        return tree if tree['state'] not in ('CALCULATING', 'PREPARING') else None

    tree = until('furnace dependency tree', prepared)
    require(tree['state'] == 'READY', f'Unexpected furnace tree state {tree["state"]}')
    rows = resources(tree['resources'])
    root = tree['root']
    require(root and not root['simulated'] and root['quantity'] == '1' and 'stone' in rows
            and root['resourceId'] == rows['stone']['id'] and 'cobblestone' in rows
            and tree['nodes'] and tree['roots'] and tree['missingResourceCount'] == 0,
            'Expected a stone tree with cobblestone and no missing ingredients')
    return tree['mode']


def check_furnace(stream, items):
    expected = {items['stone']['itemKey']: 1, items['cobblestone']['itemKey']: 31}
    quantities = {}

    def finished(delta):
        for key in delta['removed']:
            quantities.pop(key, None)
        for row in delta['definitions'] + delta['updates']:
            quantities[row['itemKey']] = row['quantity']
        return all(quantities.get(key) == value for key, value in expected.items())

    stream.wait('31 cobblestone and 1 stone via SSE', 'delta', finished)


def submit(api, path, target, key):
    cpu = path + '/cpus/' + key
    with live(api, cpu) as idle:
        require(not idle.data['isBusy'], 'Expected idle Forge CPU before submission')
        api.request(target + '/submit', {'cpuKey': key})
        idle.wait('job start on the selected Forge CPU', 'start')
        require(api.request(cpu)['isBusy'], 'The selected CPU did not start its job')
    return cpu


def stalled_job(api, cpu, diamond, other_cpu=None):
    def waiting():
        detail = api.request(cpu)
        return detail['isBusy'] and any(row['itemKey'] == diamond and row['active'] == 1 for row in detail['items'])

    until('selected CPU waiting for one diamond', waiting)
    with live(api, cpu) as busy:
        require(busy.data['isBusy'] and busy.data['finalOutput'] and busy.data['finalOutput']['itemKey'] == diamond
                and not busy.data['isPaused'], 'Expected active diamond job after reconnect')
        if busy.data['supportsPause']:
            for paused in (True, False):
                api.request(cpu + '/pause', {'paused': paused})
                busy.wait(f'CPU paused={paused}', 'delta',
                          lambda d: d['cpu'] and d['cpu']['isBusy'] and d['cpu']['isPaused'] == paused)
                require(api.request(cpu)['isPaused'] == paused, 'Pause state disagrees with SSE')
                if other_cpu:
                    other = api.request(other_cpu)
                    require(other['isBusy'] and not other['isPaused'], 'Pause affected the other virtual CPU')
        else:
            api.request(cpu + '/pause', {'paused': True}, expected=409, api_status='CPU_PAUSE_UNSUPPORTED')
        api.request(cpu + '/cancel', method='POST')
        busy.wait('job cancellation', 'invalidate')
    return 'paused and resumed' if busy.data['supportsPause'] else 'unsupported (HTTP 409)'


def exercise(api, path: str) -> dict:
    cpus = api.request(path + '/cpus')
    require(len(cpus) == 2 and all(key and cpu['name'] == 'Forge' and not cpu['isBusy']
                                   for key, cpu in cpus.items()), 'Expected two distinct idle Forge CPUs')
    furnace, chest = sorted(cpus)
    storage = path + '/items'
    items = furnace_stock(api, path)

    missing, _ = plan(api, path, items['emerald'], 'gold_ingot', missing=True)
    api.request(missing, method='DELETE')
    api.request(missing, expected=404, api_status='INVALID_ID')
    smelt, ingredients = plan(api, path, items['stone'], 'cobblestone')
    require(ingredients['cobblestone']['usedPercent'] == 1 / 32, 'Expected one of 32 stored cobblestone')
    tree = furnace_tree(api, smelt)
    with live(api, storage) as first, live(api, storage) as second:
        submit(api, path, smelt, furnace)
        for stream in (first, second):
            check_furnace(stream, items)

    def idle():
        current = api.request(path + '/cpus')
        return current.keys() == cpus.keys() and all(not cpu['isBusy'] for cpu in current.values())

    until('both Forge CPUs idle after smelting', idle)
    hold, _ = plan(api, path, items['diamond'], 'iron_ingot')
    cpu = submit(api, path, hold, chest)
    pause = stalled_job(api, cpu, items['diamond']['itemKey'])
    until('both Forge CPUs idle after cancellation', idle)

    def final_stock():
        stock = resources(api.request(storage))
        return all(stock.get(name, {}).get('quantity') == quantity for name, quantity in
                   [('cobblestone', 31), ('stone', 1), ('iron_ingot', 7), ('diamond', 0), ('emerald', 0)])

    until('one stone returned, one iron dispatched and no diamond or emerald produced', final_stock)
    return {'forgeCpus': 2, 'stone': 1, 'tree': tree, 'missing': 'gold_ingot', 'planDeleted': True,
            'pause': pause, 'jobCancelled': True, 'itemListeners': 2,
            'sse': ['GET /api/grids/{gridKey}/items/events', 'GET /api/grids/{gridKey}/cpus/{cpuKey}/events']}
