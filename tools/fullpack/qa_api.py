"""Black-box scenarios for an isolated, authenticated AE2 Web Integration server."""
from dataclasses import dataclass
import http.client
import json
import re
import time


class CheckFailed(Exception):
    """The game answered, but an expected behavior was missing."""


def require(condition, message):
    if not condition:
        raise CheckFailed(message)


def until(label, probe, timeout=90):
    deadline = time.monotonic() + timeout
    while True:
        result = probe()
        if result:
            return result
        if time.monotonic() >= deadline:
            raise CheckFailed('Timed out waiting for ' + label)
        time.sleep(0.5)


class Api:
    def __init__(self, port):
        self.port = port
        self.token = None
        self.operations = set()

    def request(self, path, body=None, expected=None, method=None, envelope=False, api_status=None):
        method = method or ('GET' if body is None else 'POST')
        route = path.split('?', 1)[0]
        for segment, key in (('grids', 'gridKey'), ('cpus', 'cpuKey'), ('standing-orders', 'orderKey'),
                             ('crafting-plans', 'planId'), ('crafting-history', 'entryId'),
                             ('resource-pin-groups', 'groupKey'), ('resource-pins', 'pinKey'),
                             ('icon-packs', 'packId'), ('pages', 'pageDigest')):
            route = re.sub('/' + segment + '/[^/]+', '/' + segment + '/{' + key + '}', route)
        operation = method + ' /api' + route
        headers = {'Content-Type': 'application/json'}
        if self.token:
            headers['Authorization'] = 'Bearer ' + self.token
        # Never forward a local credential to a proxy or follow a redirect.
        client = http.client.HTTPConnection('127.0.0.1', self.port, timeout=20)
        try:
            client.request(method, '/api' + path,
                           None if body is None else json.dumps(body), headers)
            response = client.getresponse()
            if expected is not None:
                require(response.status == expected, f'{operation}: expected HTTP {expected}, got {response.status}')
                if api_status:
                    actual = json.loads(response.read(65536)).get('status')
                    require(actual == api_status, f'{operation}: expected {api_status}, got {actual}')
                self.operations.add(operation)
                return
            data = response.read(64 * 1024 * 1024 + 1)
            require(len(data) <= 64 * 1024 * 1024, f'{operation}: JSON response exceeded 64 MiB')
            payload = json.loads(data)
            require(200 <= response.status < 300 and payload['status'] == 'OK',
                    f'{operation}: HTTP {response.status}, status {payload.get("status")}')
            self.operations.add(operation)
            return payload if envelope else payload['data']
        finally:
            client.close()

    def login(self, password):
        self.request('/server/settings', expected=401, api_status='UNAUTHORIZED')
        self.token = self.request('/auth/login', {'username': 'Admin', 'password': password, 'rememberMe': False})['token']
        self.request('/server/settings')

    def logout(self):
        self.request('/auth/logout', {})
        self.request('/server/settings', expected=401, api_status='UNAUTHORIZED')
        self.token = None

    def grids(self):
        return until('an online ME controller (check offline chunk loading)', lambda: self.request('/grids'))

    def survey(self):
        result = []
        for grid in self.grids():
            path = '/grids/' + grid['key']
            cpus = self.request(path + '/cpus')
            items = self.request(path + '/items')
            result.append({'key': grid['key'], 'cpus': len(cpus),
                           'busy': sum(cpu['isBusy'] for cpu in cpus.values()),
                           'resourceTypes': len(items), 'craftable': sum(item['craftable'] for item in items)})
        return result


@dataclass(frozen=True)
class Recipe:
    ingredient: str
    stock: int
    product: str
    consumed: int
    produced: int


def keep_stocked(product, target, batch, cpu=None):
    selection = {'type': 'specific', 'key': cpu} if cpu is not None else {'type': 'any'}
    return {
        'trigger': {'type': 'not', 'child': {'type': 'stockAtLeast', 'resource': product, 'amount': target}},
        'action': {'resource': product, 'amount': {'type': 'fillTo', 'target': target, 'maxBatch': batch},
                   'options': {'lightMode': False, 'ignoreMissing': False}, 'cpu': selection},
    }


class Network:
    def __init__(self, api, recipe, path):
        self.api = api
        self.recipe = recipe
        self.path = path

    def idle(self):
        cpus = self.api.request(self.path + '/cpus')
        return len(cpus) == 1 and not next(iter(cpus.values()))['isBusy']

    def inventory(self, batches):
        recipe = self.recipe
        def check():
            items = self.api.request(self.path + '/items')
            by_id = {f"{row['registryNamespace']}:{row['registryPath']}": row for row in items}
            raw = by_id.get(recipe.ingredient)
            output = by_id.get(recipe.product)
            if (len(items) == 2 and raw and raw['quantity'] == recipe.stock - batches * recipe.consumed and output
                    and output['craftable'] and output['quantity'] == batches * recipe.produced
                    and output['itemKey'] and self.idle()):
                return output['itemKey']
        return until(f'one idle CPU, {recipe.stock - batches * recipe.consumed} {recipe.ingredient} '
                     f'and {batches * recipe.produced} craftable {recipe.product}', check)

    def craft(self, product, batches=1):
        path = self.path + '/crafting-plans'
        job = self.api.request(path, {'itemKey': product, 'quantity': self.recipe.produced})
        plan = path + '/' + str(job['jobId'])
        def calculated():
            data = self.api.request(plan)
            return data if data['isDone'] else None
        result = until('crafting calculation', calculated)
        require(not result['isSimulating'], 'Fixture recipe has missing ingredients')
        self.api.request(plan + '/submit', {})
        return self.inventory(batches)

    def target(self, product, batches):
        return keep_stocked(product, self.recipe.produced * batches, self.recipe.produced)

    def order(self, product):
        path = self.path + '/standing-orders'
        definition = {'name': 'Fullpack QA', 'enabled': True, 'cooldownSeconds': 0, **self.target(product, 1)}
        listing = self.api.request(path, definition)
        require(listing['serverEnabled'] and listing['gridEnabled'] and len(listing['orders']) == 1,
                'Expected one enabled standing order')
        key = listing['orders'][0]['orderKey']
        self.inventory(1)
        self.refresh(key, 1)
        return key

    def refresh(self, key, batches):
        # A completed craft can wait for the next periodic stock sample for several minutes.
        self.api.request(self.path + '/standing-orders/' + key + '/run', {}, expected=202, api_status='OK')
        self.order_idle(key, self.recipe.produced)
        self.inventory(batches)

    def order_idle(self, key, submitted):
        def check():
            orders = self.api.request(self.path + '/standing-orders')['orders']
            require(len(orders) == 1 and orders[0]['orderKey'] == key and orders[0]['definition']['enabled'],
                    'Missing or changed standing order')
            state = orders[0]['status']
            return state and state['status'] == 'IDLE' and state['lastSubmittedAmount'] == submitted
        until('satisfied standing order without a duplicate submission', check)

    def resume_order(self, key, product):
        order = self.path + '/standing-orders/' + key
        # A deserialized IDLE status alone cannot prove that the restarted scheduler runs.
        self.api.request(order, self.target(product, 2), method='PATCH')
        self.inventory(2)
        self.refresh(key, 2)
        change = {'enabled': False, 'expected': {'enabled': True}}
        saved = self.api.request(order, change, method='PATCH')
        require(not saved['orders'][0]['definition']['enabled'], 'Order still enabled after edit')
        self.api.request(order, change, method='PATCH', expected=409, api_status='STANDING_ORDER_CHANGED')
        require(not self.api.request(order, method='DELETE')['orders'], 'Deleted order still present')
