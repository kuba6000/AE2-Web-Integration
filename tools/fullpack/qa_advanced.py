"""Exercise the free-capacity CPU and independent virtual jobs of one Advanced AE core."""
from dataclasses import dataclass

from progress import status
from qa_api import require, until
import qa_orders
from qa_processing import plan, resources, stalled_job


# A standalone core forms automatically above the furnace grid's energy cell in the restored copy.
PLACE_CORE = 'setblock 8 77 13 advanced_ae:quantum_core{customName:"Quantum"} keep'


@dataclass(frozen=True)
class Quantum:
    path: str
    forge: frozenset[str]
    free: str
    capacity: int
    held: str
    diamond: str


def _active(cpu, output):
    return cpu['isBusy'] and cpu['finalOutput'] and cpu['finalOutput']['itemKey'] == output


def _check_capacity(cpus, core, jobs):
    require(cpus.keys() == core.forge | {core.free} | jobs, 'Unexpected CPU keys on the Quantum grid')
    free = cpus[core.free]
    require(not free['isBusy'] and free['acceptsPlayerJobs'] and free['name'] == 'Quantum'
            and free['availableStorage'] > 0,
            'The original free-capacity key must still accept work')
    require(all(cpus[k]['isBusy'] and not cpus[k]['acceptsPlayerJobs'] and cpus[k]['name'] == 'Quantum'
                and cpus[k]['availableStorage'] > 0 for k in jobs)
            and free['availableStorage'] + sum(cpus[k]['availableStorage'] for k in jobs) == core.capacity,
            'Virtual CPUs and remaining storage do not account for the original Quantum capacity')


def _new_job(api, path, previous, output):
    def started():
        current = api.request(path + '/cpus')
        added = current.keys() - previous.keys()
        if len(added) == 1:
            key = added.pop()
            if _active(current[key], output['itemKey']):
                return key, current

    return until('a new virtual CPU for ' + output['registryPath'], started, 15)


def start(api, path):
    def formed():
        cpus = api.request(path + '/cpus')
        return cpus if len(cpus) == 3 and sum(c['name'] == 'Quantum' for c in cpus.values()) == 1 else None

    cpus = until('the named Advanced AE core alongside the two Forge CPUs', formed, 30)
    free = next(k for k, c in cpus.items() if c['name'] == 'Quantum')
    idle = cpus[free]
    forge = frozenset(cpus) - {free}
    require(all(cpus[k]['name'] == 'Forge' for k in forge) and not idle['isBusy'] and idle['acceptsPlayerJobs']
            and idle['supportsPause'] and idle['availableStorage'] == 256 * 1024 * 1024 and idle['coProcessors'] == 12,
            f'Expected an idle Quantum Computer with coprocessors: {idle}')
    api.request(path + '/settings', {'isTracked': True, 'trackMachineCrafting': True}, method='PATCH')
    return _hold(api, path, cpus, free, forge)


def _hold(api, path, cpus, free, forge):
    items = resources(api.request(path + '/items'))
    diamond = items['diamond']
    target, _ = plan(api, path, diamond, 'iron_ingot')
    api.request(target + '/submit', {'cpuKey': free})

    held, current = _new_job(api, path, cpus, diamond)
    core = Quantum(path, forge, free, cpus[free]['availableStorage'], held, diamond['itemKey'])
    _check_capacity(current, core, {held})
    detail = until('diamond dispatched to Hold', lambda: _waiting(api, core), 15)
    require([r['source'] for r in detail['requesters']] == ['WEB'], 'Wrong requester for the virtual CPU')
    until('one iron ingot consumed by Hold', lambda: resources(api.request(path + '/items'))['iron_ingot']['quantity']
          == items['iron_ingot']['quantity'] - 1, 15)
    return core


def _waiting(api, core):
    detail = api.request(core.path + '/cpus/' + core.held)
    if _active(detail, core.diamond) and any(r['itemKey'] == core.diamond and r['active'] == 1 for r in detail['items']):
        return detail


def finish(api, core, standing_orders):
    path = core.path
    listing = path + '/cpus'
    held = listing + '/' + core.held
    cpus = api.request(listing)
    _check_capacity(cpus, core, {core.held})
    require(_waiting(api, core) and all(not cpus[k]['isBusy'] for k in core.forge),
            'Expected the original virtual job alongside two idle Forge CPUs')
    stock = resources(api.request(path + '/items'))
    stone = stock['stone']
    history = path + '/crafting-history'
    prior = {job['id'] for job in api.request(history + '?limit=100')}
    order = None
    target, _ = plan(api, path, stone, 'cobblestone')
    if standing_orders:
        # A busy virtual CPU is a valid key, but must not fall back to automatic placement.
        api.request(target + '/submit', {'cpuKey': core.held}, expected=409, api_status='FAIL')
        api.request(target, method='DELETE')
        order = qa_orders.create(api, path, core.free, 'Quantum stone', stone['itemKey'], stone['quantity'] + 1)
        # The previous order just refreshed this grid. Extra stock reads are spaced 30 seconds apart.
        running = qa_orders.wait_status(api, path, order, 'CRAFTING')
    else:
        api.request(target + '/submit', {'cpuKey': core.free})

    smelt, current = _new_job(api, path, cpus, stone)
    _check_capacity(current, core, {core.held, smelt})
    require(_active(current[core.held], core.diamond) and all(not current[k]['isBusy'] for k in core.forge),
            'Quantum smelt displaced the original job or ran on a Forge CPU')
    if order:
        require(running['activeCpuKey'] == smelt and running['lastSubmittedAmount'] == 1,
                f'The order must identify the executing virtual CPU: {running}')
    pause = stalled_job(api, held, core.diamond, other_cpu=listing + '/' + smelt)
    require(pause == 'paused and resumed', 'Advanced AE must support pausing virtual CPUs')

    def cancelled():
        current = api.request(listing)
        return current if core.held not in current else None

    remaining = until('removal of only the cancelled CPU', cancelled, 5)
    _check_capacity(remaining, core, {smelt})
    require(_active(remaining[smelt], stone['itemKey']), 'Cancelling the diamond interrupted the smelt')
    api.request(held, expected=404, api_status='CPU_NOT_FOUND')

    def completed():
        current = api.request(listing)
        items = resources(api.request(path + '/items'))
        if (smelt not in current and items['stone']['quantity'] == stone['quantity'] + 1
                and items['cobblestone']['quantity'] == stock['cobblestone']['quantity'] - 1
                and items['diamond']['quantity'] == 0):
            _check_capacity(current, core, set())
            return True

    until('one returned stone and fully released Quantum storage', completed)
    api.request(listing + '/' + smelt, expected=404, api_status='CPU_NOT_FOUND')
    if order:
        endpoint = path + '/standing-orders/' + order
        api.request(endpoint + '/run', {}, expected=202, api_status='OK')
        final = qa_orders.wait_status(api, path, order, 'IDLE')
        require(final['activeCpuKey'] is None and final['lastSubmittedAmount'] == 1 and completed(),
                f'Quantum order retained a retired CPU or duplicated its smelt: {final}')
        require(not api.request(endpoint, method='DELETE')['orders'], 'Orphaned order')
    cancellation = _check_cancellation(api, core, prior, smelt, standing_orders)
    _check_smelt(api, history, prior, stone['itemKey'], order)
    return {'freeCpuKey': core.free, 'heldCpuKey': core.held, 'smeltCpuKey': smelt,
            'capacity': core.capacity, 'restored': standing_orders, 'requester': 'STANDING_ORDER' if order else 'WEB',
            'provider': 'Smelter', 'concurrentJobs': 2, 'cancelledDiamond': cancellation}


def _check_smelt(api, history, prior, stone, order):
    jobs = until('the Quantum smelt in history', lambda: [
        job for job in api.request(history + '?limit=100')
        if job['id'] not in prior and job['finalOutput']['itemKey'] == stone])
    require(len(jobs) == 1 and not jobs[0]['wasCancelled'] and jobs[0]['finalOutput']['quantity'] == 1,
            'Missing or duplicate Quantum smelt')
    detail = api.request(history + '/' + jobs[0]['id'])
    actors = [(r['source'], r.get('orderKey')) for r in detail['requesters']]
    require(actors == [('STANDING_ORDER' if order else 'WEB', order)] and len(detail['items']) == 1
            and detail['items'][0]['itemKey'] == stone and detail['items'][0]['craftedTotal'] == 1
            and detail['items'][0]['providers'] == ['Smelter'], 'Wrong Quantum requester or provider in history')


def _check_cancellation(api, core, prior, smelt, restarted):
    history = core.path + '/crafting-history'
    key = core.held
    if restarted:
        # A job restored from disk has no in-memory timings. Reuse the released slot for a tracked cancellation.
        prior = {job['id'] for job in api.request(history + '?limit=100')}
        listing = core.path + '/cpus'
        fresh = _hold(api, core.path, api.request(listing), core.free, core.forge)
        key = fresh.held
        require(fresh.held not in (core.held, smelt), 'A retired virtual CPU key was reused')
        stalled_job(api, listing + '/' + fresh.held, core.diamond)
        until('retirement of the replacement virtual CPU', lambda: fresh.held not in api.request(listing), 5)
        _check_capacity(api.request(listing), core, set())

    jobs = until('cancelled Quantum job in history', lambda: [
        job for job in api.request(history + '?limit=100')
        if job['id'] not in prior and job['finalOutput']['itemKey'] == core.diamond])
    require(len(jobs) == 1 and jobs[0]['wasCancelled'], 'Expected one tracked cancellation')
    detail = api.request(history + '/' + jobs[0]['id'])
    require([r['source'] for r in detail['requesters']] == ['WEB'] and len(detail['items']) == 1
            and detail['items'][0]['itemKey'] == core.diamond and detail['items'][0]['providers'] == ['Hold'],
            'Expected the cancelled diamond at Hold')
    require(resources(api.request(core.path + '/items'))['diamond']['quantity'] == 0, 'Hold returned a diamond')
    total = detail['items'][0]['craftedTotal']
    if total:
        status(f'WARNING: cancelled Hold job reports craftedTotal={total} despite producing no diamonds')
    return {'cpuKey': key, 'historyId': jobs[0]['id'], 'craftedTotal': total, 'actual': 0}
