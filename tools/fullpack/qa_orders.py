"""Exercise two standing orders on a named pair of Forge CPUs, across a real restart."""
from dataclasses import dataclass
import gzip

from qa_api import CheckFailed, keep_stocked, require, until
from qa_processing import resources


@dataclass(frozen=True)
class Pending:
    path: str
    cpu: str
    forge: frozenset[str]
    hold: str
    queued: str
    emerald: str
    stone: str


def supply_gold(process, world, version):
    """Feed one real ingot into the return interface east of the furnace controller."""
    if version in ('1.7.10', '1.12.2'):
        from fixture_legacy import _item_id, spawn_chunk
        level = gzip.decompress((world / 'level.dat').read_bytes())
        x, z = spawn_chunk(level)
        item = _item_id(level, 'minecraft:gold_ingot') if version == '1.7.10' else '"minecraft:gold_ingot"'
        command = (f'setblock {x + 2} 65 {z + 5} minecraft:hopper 4 replace '
                   f'{{Items:[{{Slot:0b,id:{item},Count:1b,Damage:0s}}]}}')
    else:
        size = 'count:1' if version == '1.21.1' else 'Count:1b'
        command = ('setblock 10 73 13 minecraft:hopper[facing=west]'
                   f'{{Items:[{{Slot:0b,id:"minecraft:gold_ingot",{size}}}]}}')
    process.stdin.write(command + '\n')
    process.stdin.flush()


def create(api, path, cpu, name, item, target):
    definition = {'name': name, 'enabled': True, 'cooldownSeconds': 0, **keep_stocked(item, target, 1, cpu)}
    listing = api.request(path + '/standing-orders', definition)
    matches = [o['orderKey'] for o in listing['orders'] if o['definition']['name'] == name]
    require(len(matches) == 1, f'Expected one {name} order')
    return matches[0]


def wait_status(api, path, key, expected, timeout=90):
    observed = None

    def check():
        nonlocal observed
        listing = api.request(path + '/standing-orders')
        order = next((o for o in listing['orders'] if o['orderKey'] == key), None)
        require(order and not order['invalid'] and order['definition']['enabled'], f'Order {key} missing or invalid')
        state = order['status']
        observed = state
        if state:
            require(state['status'] not in ('SUBMIT_FAILED', 'UNAVAILABLE', 'DISABLED', 'SWITCHED_OFF'),
                    f'Order {key} failed while waiting for {expected}: {state}')
            if state['status'] == expected:
                return state
    try:
        return until(f'{key} to reach {expected}', check, timeout)
    except CheckFailed as error:
        raise CheckFailed(f'{error} (last status for {key}: {observed})') from error


def forge_cpus(api, pending):
    # Other clusters can run independent jobs on this grid during the restart.
    return {k: c for k, c in api.request(pending.path + '/cpus').items() if k in pending.forge}


def check_queue(api, pending):
    waiting = wait_status(api, pending.path, pending.queued, 'WAITING_FOR_CPU')
    require(waiting['reason'] == 'SELECTED_CPU_UNAVAILABLE' and waiting['lastSubmittedAmount'] == 0,
            f'Expected waiting on the selected CPU: {waiting}')
    cpus = forge_cpus(api, pending)
    require(len(cpus) == 2 and sum(c['isBusy'] for c in cpus.values()) == 1 and cpus[pending.cpu]['isBusy'],
            'Expected the other Forge CPU to remain idle')
    detail = api.request(pending.path + '/cpus/' + pending.cpu)
    require(detail['finalOutput']['itemKey'] == pending.emerald and
            any(r['itemKey'] == pending.emerald and r['active'] == 1 for r in detail['items']),
            'Expected the selected CPU to be waiting for one emerald')
    return waiting


def start(api, path, process, world, version):
    # Keep the five-minute sampling interval. A periodic read must not conceal a missed retry.
    api.request(path + '/settings', {'isTracked': True, 'trackMachineCrafting': True}, method='PATCH')
    cpus = api.request(path + '/cpus')
    cpu = next(k for k, c in cpus.items() if c['availableStorage'] == 4096)
    items = resources(api.request(path + '/items'))
    emerald = items['emerald']['itemKey']
    stone = items['stone']['itemKey']
    hold = create(api, path, cpu, 'Hold for gold', emerald, 1)
    blocked = wait_status(api, path, hold, 'BLOCKED_MISSING')
    require(blocked['reason'] == 'MISSING_INGREDIENTS' and blocked['lastSubmittedAmount'] == 0
            and len(blocked['missing']) == 1 and blocked['missing'][0]['amount'] == 1,
            f'Expected one missing gold ingot: {blocked}')

    def supplied():
        gold = resources(api.request(path + '/items')).get('gold_ingot')
        return gold if gold and gold['quantity'] == 1 else None

    supply_gold(process, world, version)
    gold = until('one new ingot through the furnace return interface', supplied, 15)
    require(gold['itemKey'] and blocked['missing'][0]['resource'] == gold['itemKey'],
            f'Missing ingredient does not match the delivered gold: {blocked["missing"]}')
    active = wait_status(api, path, hold, 'CRAFTING', timeout=45)
    due = blocked['nextCheckAt']
    require(due > blocked['changedAt'] and due <= active['craftingSince'] <= due + 15000,
            f'Expected automatic retry at {due}, got {active["craftingSince"]}')
    require(active['activeCpuKey'] == cpu and active['lastSubmittedAmount'] == 1,
            f'Expected automatic recovery on the selected CPU: {active}')
    queued = create(api, path, cpu, 'Queued stone', stone, 2)
    pending = Pending(path, cpu, frozenset(cpus), hold, queued, emerald, stone)
    check_queue(api, pending)
    return pending


def resume(api, pending):
    path = pending.path
    until('the restored Forge grid', lambda: any('/grids/' + g['key'] == path for g in api.request('/grids')))
    until('the restored Forge CPUs', lambda: len(forge_cpus(api, pending)) == 2)
    observed = wait_status(api, path, pending.hold, 'WAITING_FOR_CRAFTING')
    require(observed['activeCpuKey'] == pending.cpu and observed['lastSubmittedAmount'] == 0,
            f'Expected the order to observe its existing job after restart: {observed}')
    waiting = check_queue(api, pending)
    orders = path + '/standing-orders/'
    # The chest intentionally cannot produce an emerald. Stop its owner before freeing the CPU.
    api.request(orders + pending.hold, method='DELETE')
    cpu = path + '/cpus/' + pending.cpu
    api.request(cpu + '/cancel', method='POST')
    running = wait_status(api, path, pending.queued, 'CRAFTING', timeout=15)
    require(running['nextCheckAt'] == waiting['nextCheckAt'] and running['craftingSince'] < waiting['nextCheckAt'],
            f'Waiting order needed a new stock sample to start: {running}')
    require(running['activeCpuKey'] == pending.cpu and running['lastSubmittedAmount'] == 1
            and api.request(cpu)['finalOutput']['itemKey'] == pending.stone,
            f'The queued order did not start on the released CPU: {running}')

    def complete():
        stock = resources(api.request(path + '/items'))
        cpus = forge_cpus(api, pending)
        return (stock['stone']['quantity'] == 2 and stock['cobblestone']['quantity'] == 30
                and stock['emerald']['quantity'] == 0 and not stock.get('gold_ingot', {}).get('quantity')
                and len(cpus) == 2 and all(not c['isBusy'] for c in cpus.values()))

    until('exactly one additional smelt and both CPUs idle', complete)
    api.request(orders + pending.queued + '/run', {}, expected=202, api_status='OK')
    final = wait_status(api, path, pending.queued, 'IDLE')
    require(final['lastSubmittedAmount'] == 1 and complete(), 'Duplicated stone after CPU handoff')
    history = path + '/crafting-history'
    jobs = until('the automatic stone job in history', lambda: [
        job for job in api.request(history + '?limit=100') if job['finalOutput']['itemKey'] == pending.stone])
    require(len(jobs) == 1 and not jobs[0]['wasCancelled'] and jobs[0]['finalOutput']['quantity'] == 1,
            'Expected one completed automatic smelt')
    detail = api.request(history + '/' + jobs[0]['id'])
    require(len(detail['requesters']) == 1 and detail['requesters'][0]['source'] == 'STANDING_ORDER'
            and detail['requesters'][0]['orderKey'] == pending.queued,
            f'Wrong stone order in history: {detail["requesters"]}')
    require(len(detail['items']) == 1 and detail['items'][0]['itemKey'] == pending.stone
            and detail['items'][0]['craftedTotal'] == 1 and detail['items'][0]['providers'] == ['Smelter'],
            f'Unexpected stone production history: {detail["items"]}')
    require(not api.request(orders + pending.queued, method='DELETE')['orders'], 'Orphaned order')
    return {'missing': 'gold_ingot', 'automaticRetry': True, 'activeAcrossRestart': True, 'sameSample': True,
            'selectedCpuBytes': 4096, 'extraStone': 1, 'provider': 'Smelter'}
