"""Check Hydro imports and exports against persisted history."""
import gzip
from urllib.parse import urlencode

from qa_api import CheckFailed, require, until
from qa_processing import resources


def deliveries(world, version):
    """Aim hoppers west and south into the two full-block return interfaces."""
    legacy = version in ('1.7.10', '1.12.2')
    item = '"minecraft:iron_ingot"'
    apple = '"minecraft:apple"'
    if legacy:
        from fixture_legacy import _item_id, spawn_chunk
        level = gzip.decompress((world / 'level.dat').read_bytes())
        x, z = spawn_chunk(level)
        y = 65
        if version == '1.7.10':
            item = _item_id(level, 'minecraft:iron_ingot')
            apple = _item_id(level, 'minecraft:apple')
    else:
        x, y, z = 8, 73, 8

    def stack(slot, identifier, amount):
        size = f'count:{amount}' if version == '1.21.1' else f'Count:{amount}b'
        damage = ',Damage:0s' if legacy else ''
        return f'{{Slot:{slot}b,id:{identifier},{size}{damage}}}'

    for pos, hopper_x, hopper_z, face, meta, amount in (
            ((x + 1, y, z - 5), x + 2, z - 5, 'west', 4, 1),
            ((x, y, z - 6), x, z - 7, 'south', 3, 2)):
        block = f'setblock {hopper_x} {y} {hopper_z} minecraft:hopper'
        direction = f' {meta} replace ' if legacy else f'[facing={face}]'
        items = stack(0, item, amount)
        if face == 'west':
            items += ',' + stack(1, apple, 3)
        yield pos, amount, block + direction + f'{{Items:[{items}]}}'


def exercise(api, paths, process, world, version):
    path = paths['fluids']
    if version in ('1.7.10', '1.12.2'):
        import fixture_legacy
        commands = fixture_legacy.export_bus(world, version)
    else:
        import fixture_modern
        commands = fixture_modern.export_bus(version)
    for command in commands:
        process.stdin.write(command + '\n')
    process.stdin.flush()

    settings = {'isFlowTracked': True, 'deviceFlowTracked': True, 'flowFlushIntervalSeconds': 60}
    saved = api.request(path + '/settings', settings, method='PATCH')
    require(all(saved.get(key) == value for key, value in settings.items()),
            'Hydro grid did not enable device tracking with 60-second flow intervals')

    # A normal /items read does not open a live terminal. Wait for the coordinator to attach
    # the configured flow capture before the first hopper tick, including on slow server starts.
    def attached():
        view = api.request(path + '/items', envelope=True)
        return (view.get('recent') or {}).get('flowSince') is not None

    until('Hydro flow capture to start', attached, 30)

    def iron():
        return resources(api.request(path + '/items')).get('iron_ingot', {})

    require(not iron().get('quantity'), 'Unexpected iron on the Hydro grid before device tracking')
    expected = {}
    for pos, amount, command in deliveries(world, version):
        expected[pos] = amount
        process.stdin.write(command + '\n')
    if version in ('1.20.1', '1.21.1'):
        # The provider connects directly to the south side of the Hydro controller.
        expected[(8, 73, 4)] = 4
        size = 'count:4' if version == '1.21.1' else 'Count:4b'
        process.stdin.write('setblock 8 73 4 ae2:pattern_provider{customName:"Intake"}\n')
        process.stdin.write('setblock 8 73 5 minecraft:hopper[facing=north]'
                            f'{{Items:[{{Slot:0b,id:"minecraft:iron_ingot",{size}}}]}}\n')
    process.stdin.flush()

    def received():
        row = iron()
        return row.get('itemKey') if row.get('quantity') == sum(expected.values()) else None

    key = until(f'{sum(expected.values())} iron ingots from the Hydro devices', received, 30)
    history_path = path + '/tracking/resources?minutes=60&sort=NAME'
    activity = {}

    def recorded():
        nonlocal activity
        page = api.request(history_path, envelope=True)
        activity = page['activity']
        apple = resources(page['data']).get('apple', {}).get('itemKey')
        if (int(activity.get(key, {}).get('input', 0)) >= sum(expected.values())
                and apple and int(activity.get(apple, {}).get('input', 0)) >= 3
                and int(activity[apple]['output']) >= 3):
            return page['windowEnd'], apple

    try:
        end, apple = until('persisted iron imports and apple exports', recorded, 150)
    except CheckFailed as error:
        raise CheckFailed(f'{error}. Expected {expected} and 3 exported apples, last activity {activity}') from error

    devices = path + f'/tracking/devices?minutes=60&until={end}'
    catalog = {row['deviceId']: row for row in api.request(devices)}
    rows = api.request(devices + '&' + urlencode({'itemKey': key}))
    east = next(pos for pos, amount in expected.items() if amount == 1)
    require(len(rows) == len(expected), f'Expected distinct iron initiators at {expected}, got {rows}')
    initiators = {}
    for row in rows:
        pos = row['x'], row['y'], row['z']
        device = row['deviceId']
        require(device.isdecimal() and device not in initiators.values() and pos in expected,
                f'Unexpected iron initiator {row}, remaining locations {expected}')
        initiators[pos] = device
        require(row['dimension'] and row['side'] == 'NONE' and row['type'],
                f'Expected a full-block device at {pos}, got {row}')
        amount = expected.pop(pos)
        require(row['input'] == str(amount) and row['output'] == '0'
                and 0 < int(row['inputOperations']) <= amount and row['outputOperations'] == '0',
                f'Expected {amount} accepted iron at {pos}, got {row}')
        if pos == (8, 73, 4):
            require(row['type'] == 'ae2:pattern_provider' and row['name'] == 'Intake',
                    f'Expected named ME Pattern Provider at {pos}, got {row}')
        elif version in ('1.7.10', '1.12.2'):
            require(row['name'] == 'Return', f'Expected two interfaces sharing the name Return, got {row}')
    result = verify_history(api, path, end, catalog, 'Iron', key, rows, activity[key])

    apple_query = devices + '&' + urlencode({'itemKey': apple})
    exports = api.request(apple_query)
    x, y, z = east
    bus = (x - 2, y + 1, z)
    bus_type = {'1.7.10': 'appliedenergistics2:item.ItemMultiPart@260',
                '1.12.2': 'appliedenergistics2:part@260'}.get(version, 'ae2:export_bus')
    require(len(exports) == 2 and sum(row['deviceId'] == initiators[east] for row in exports) == 1,
            f'Expected one apple input and one export bus, got {exports}')
    for row in exports:
        if row['deviceId'] == initiators[east]:
            require(row['input'] == '3' and 0 < int(row['inputOperations']) <= 3
                    and row['output'] == row['outputOperations'] == '0',
                    f'Expected 3 apple imports at {east}, got {row}')
        else:
            require(row['deviceId'].isdecimal() and row['deviceId'] not in initiators.values()
                    and row['dimension'] == catalog[initiators[east]]['dimension']
                    and (row['x'], row['y'], row['z']) == bus and row['side'] == 'WEST' and row['type'] == bus_type,
                    f'Expected WEST {bus_type} at {bus}, got {row}')
            require(row['input'] == row['inputOperations'] == '0'
                    and row['output'] == row['outputOperations'] == '3',
                    f'Expected 3 apple exports in 3 operations at {bus}, got {row}')
    result['export'] = verify_history(api, path, end, catalog, 'Apple', apple, exports, activity[apple])
    # Neither a resource nor a device ID may expose Hydro activity on another network.
    other = paths['assembly'] + '/tracking/'
    bus_id = next(row['deviceId'] for row in exports if row['side'] == 'WEST')
    require(api.request(other + f'devices?minutes=60&until={end}&' + urlencode({'itemKey': apple})) == [],
            'Hydro apple initiators leaked into the assembly grid')
    require(api.request(other + f'resources?deviceId={bus_id}&minutes=60&until={end}') == [],
            'Hydro bus history leaked into the assembly grid')
    require(api.request(apple_query + '&archive=true') == exports,
            'Archive and live device lists disagree for the same Hydro interval')
    api.request(other + f'devices?minutes=60&until={end}&after={bus_id}', expected=409, api_status='STALE_CURSOR')
    result['windowEnd'] = end
    return result


def verify_history(api, path, end, catalog, label, key, rows, total):
    fields = ('input', 'output', 'inputOperations', 'outputOperations')
    for row in rows:
        device = row['deviceId']
        require(device in catalog and all(catalog[device][field] == row[field]
                for field in ('dimension', 'x', 'y', 'z', 'side', 'type', 'name'))
                and all(int(catalog[device][field]) >= int(row[field])
                        for field in ('inputOperations', 'outputOperations')),
                f'Device catalog disagrees with {label} attribution for {row}')
        history = api.request(path + f'/tracking/resources?deviceId={device}&minutes=60&sort=NAME&until={end}', envelope=True)
        counters = {field: row[field] for field in fields}
        require(history['activity'].get(key) == counters and any(item['itemKey'] == key for item in history['data']),
                f'{label} history for device {device} disagrees with {counters}: {history["activity"]}')
    require(total == {field: str(sum(int(row[field]) for row in rows)) for field in fields},
            f'{label} totals for Hydro disagree with the devices: {total}, {rows}')
    return {'itemKey': key, 'devices': rows, 'total': total}
