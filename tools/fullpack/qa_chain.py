"""Optional stock Forge 1.20.1 scenario on a fresh, empty dedicated server."""
from fixture_modern import platform
from stations_modern import stations
from qa_api import keep_stocked, require, until
from qa_processing import resources
from server_qa import place


STAGES = {
    'stone': (4, 'Smelter', (9, 76, 13)),
    'stone_bricks': (4, 'Bricks', (7, 74, 13)),
    'stone_brick_slab': (6, 'Slabs', (8, 74, 12)),
}
ORDER = 'Stone brick slabs'


def assembler(provider, machine, name, source, output, count, slots):
    ingredient = f'{{id:"minecraft:{source}",Count:1b}}'
    cells = ','.join(ingredient if i in slots else '{}' for i in range(9))
    pattern = ('{Slot:0,id:"ae2:crafting_pattern",Count:1b,tag:{'
               f'in:[{cells}],out:{{id:"minecraft:{output}",Count:{count}b}},recipe:"minecraft:{output}"}}}}')
    return [f'setblock {machine} ae2:molecular_assembler',
            f'setblock {provider} ae2:pattern_provider{{customName:"{name}",patterns:[{pattern}]}}']


def commands(world):
    return (platform() + stations('1.20.1', world, 8, 73, 8, furnace_only=True)
            + assembler('7 74 13', '6 74 13', 'Bricks', 'stone', 'stone_bricks', 4, (0, 1, 3, 4))
            + assembler('8 74 12', '8 74 11', 'Slabs', 'stone_bricks', 'stone_brick_slab', 6, (0, 1, 2)))


def check_tree(tree):
    root = tree['root']
    require(tree['state'] == 'READY' and not tree['partial'] and tree['missingComplete']
            and not tree['missingResourceCount'] and not tree['limits']
            and not root['simulated'] and root['quantity'] == '6', 'Expected a complete six-slab tree')
    nodes = {row['id']: row for row in tree['nodes']}
    recipes = {row['id']: row for row in tree['recipes']}
    ids = {name: row['id'] for name, row in resources(tree['resources']).items()}
    require(len(nodes) == 8 and len(recipes) == 3 and root['resourceId'] == ids['stone_brick_slab'],
            'Wrong dependency graph or root')

    def follow(node, relation, quantity):
        edge, = node['children']
        require(edge['relation'] == relation and int(edge['quantity']) == quantity and not edge['missing'],
                f'Expected {relation} of {quantity}, got {edge}')
        return nodes[edge['nodeId']]

    root_id, = tree['roots']
    node = nodes[root_id]
    for output, wanted, crafts, source, used in (
            ('stone_brick_slab', 6, 1, 'stone_bricks', 3),
            ('stone_bricks', 3, 1, 'stone', 4),
            ('stone', 4, 4, 'cobblestone', 4)):
        require(node['kind'] == 'REQUEST' and node['resourceId'] == ids[output], f'Expected {output} request')
        task = follow(node, 'CRAFT', wanted)
        require(task['kind'] == 'TASK' and int(task['crafts']) == crafts and task['complete'],
                f'Expected {crafts} crafts of {output}')
        recipe = recipes[task['recipeId']]
        product, = recipe['outputs']
        group, = recipe['inputs']
        ingredient, = group['candidates']
        require(product['resourceId'] == ids[output] and int(product['quantity']) * crafts == STAGES[output][0]
                and ingredient['resourceId'] == ids[source]
                and int(ingredient['quantity']) * int(group['multiplier']) * crafts == used,
                f'Wrong {source} to {output} recipe')
        node = follow(task, 'CHILD_REQUEST', used)
    stored = follow(node, 'CONTRIBUTION', 4)
    require(node['kind'] == 'REQUEST' and node['resourceId'] == stored['resourceId'] == ids['cobblestone']
            and stored['contribution'] == 'STORAGE', 'Expected four cobblestone from storage')


def preview(api, path, product):
    plans = path + '/crafting-plans'
    job = api.request(plans, {'itemKey': product, 'quantity': 6})
    target = plans + '/' + str(job['jobId'])

    def calculated():
        plan = api.request(target)
        return plan if plan['isDone'] else None

    def prepared():
        tree = api.request(target + '/tree')
        return tree if tree['state'] not in ('CALCULATING', 'PREPARING') else None

    plan = until('slab plan', calculated)
    output = plan['finalOutput']
    require(not plan['isSimulating'] and not plan['autoStart'] and output['itemKey'] == product
            and output['quantity'] == 6, 'Expected a feasible manual six-slab preview')
    amounts = {name: (row['stored'], row['requested'], row['missing'])
               for name, row in resources(plan['plan']).items()}
    require(amounts == {'cobblestone': (4, 0, 0), 'stone': (0, 4, 0), 'stone_bricks': (0, 4, 0),
                        'stone_brick_slab': (0, 6, 0)}, f'Unexpected plan quantities {amounts}')
    tree = until('slab dependency tree', prepared)
    check_tree(tree)
    api.request(target, method='DELETE')
    api.request(target, expected=404, api_status='INVALID_ID')
    return plan, tree


def check_history(rows, job, output, key):
    fields = ('timeStarted', 'timeDone', 'finalOutput', 'wasCancelled', 'requesters')
    require(len(rows) == 1 and all(rows[0][field] == job[field] for field in fields)
            and not job['wasCancelled'] and job['finalOutput'] == output, 'Expected one completed slab job')
    requester, = job['requesters']
    require(requester['source'] == 'STANDING_ORDER' and requester['orderKey'] == key
            and requester['orderName'] == ORDER and requester['player'] is None, f'Wrong requester {requester}')
    items = resources(job['items'])
    providers = {row['name']: row for row in job['interfaceShare']}
    require(len(job['items']) == len(job['interfaceShare']) == len(STAGES) and items.keys() == STAGES.keys(),
            'Expected three tracked products and three providers')
    for name, (amount, provider, xyz) in STAGES.items():
        item = items[name]
        require(item['craftedTotal'] == amount and item['providers'] == [provider] and provider in providers,
                f'Expected {amount} {name} from {provider}')
        machine = providers[provider]
        location, = machine['location']
        require(location['dimensionId'] == 'minecraft:overworld'
                and (location['x'], location['y'], location['z']) == xyz, f'Wrong {provider} location {location}')
        for series, total in ((machine, 'timingsCombined'), (item, 'timeSpentOn')):
            intervals = series['timings']
            # AE2JobTracker reads the clock again between item elapsed time and closing the interval.
            elapsed = sum(t['ended'] - t['started'] for t in intervals)
            tolerance = len(intervals) * 2 if series is item else 0
            require(series[total] > 0 and all(job['timeStarted'] <= t['started'] <= t['ended'] <= job['timeDone']
                                              for t in intervals)
                    and 0 <= elapsed - series[total] <= tolerance,
                    f'Wrong {total} for {name} at {provider}')


def exercise(api, process, world, log):
    """Place one grid, discard a preview and return evidence of the automatic job."""
    place(process, commands(world), log)
    grid, = api.grids()
    path = '/grids/' + grid['key']

    def stock(counts):
        items = resources(api.request(path + '/items'))
        if all(items.get(name, {}).get('craftable') for name in STAGES):
            cpus = api.request(path + '/cpus')
            if len(cpus) == 2 and all(not cpu['isBusy'] for cpu in cpus.values()):
                if tuple(items[name]['quantity'] for name in ('cobblestone', *STAGES, 'iron_ingot')) == counts:
                    return items

    before = until('three patterns and two idle CPUs', lambda: stock((32, 0, 0, 0, 8)))
    api.request(path + '/settings', {'isTracked': True, 'trackMachineCrafting': True}, method='PATCH')
    product = before['stone_brick_slab']['itemKey']
    plan, tree = preview(api, path, product)
    history = path + '/crafting-history'
    require(not api.request(history + '?limit=100'), 'Unexpected craft before creating the order')
    orders = path + '/standing-orders'
    target = keep_stocked(product, 6, 6)
    created = api.request(orders, {
        'name': ORDER, 'enabled': True, 'cooldownSeconds': 0,
        'trigger': {'type': 'all', 'children': [
            {'type': 'stockAtLeast', 'resource': before['cobblestone']['itemKey'], 'amount': 4},
            {'type': 'idleCpusAtLeast', 'count': 2},
            target['trigger'],
        ]},
        'action': target['action'],
    })
    order, = created['orders']
    key = order['orderKey']
    require(created['serverEnabled'] and created['gridEnabled'] and order['definition']['enabled'],
            'Expected enabled standing order')
    after = until('six slabs, one spare brick and two idle CPUs', lambda: stock((28, 0, 1, 6, 8)), 150)
    # Only request another stock sample after the automatic job has finished.
    api.request(orders + '/' + key + '/run', {}, expected=202, api_status='OK')

    def satisfied():
        current, = api.request(orders)['orders']
        status = current['status']
        if current['orderKey'] == key and status and status['status'] == 'IDLE' and status['lastSubmittedAmount'] == 6:
            return current

    final = until('satisfied six-slab order', satisfied)
    rows = until('recorded slab job', lambda: api.request(history + '?limit=100'), 20)
    job = api.request(history + '/' + rows[0]['id'] + '?icons=true')
    check_history(rows, job, plan['finalOutput'], key)
    require(stock((28, 0, 1, 6, 8)), 'Stock or CPU activity changed after order recheck')
    return {'before': before, 'plan': plan, 'tree': tree, 'created': created, 'after': after,
            'order': final, 'history-list': rows, 'history': job}
