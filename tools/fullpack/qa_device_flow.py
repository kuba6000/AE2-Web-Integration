"""Check actual ME interface and Pattern Provider imports against persisted history on the Hydro grid."""
import gzip
from urllib.parse import urlencode

from qa_api import CheckFailed, require, until
from qa_processing import resources


def deliveries(world, version):
    """Aim hoppers west and south into the two full-block return interfaces."""
    legacy = version in ('1.7.10', '1.12.2')
    item = '"minecraft:iron_ingot"'
    if legacy:
        from fixture_legacy import _item_id, spawn_chunk
        level = gzip.decompress((world / 'level.dat').read_bytes())
        x, z = spawn_chunk(level)
        y = 65
        if version == '1.7.10':
            item = _item_id(level, 'minecraft:iron_ingot')
    else:
        x, y, z = 8, 73, 8

    for pos, hopper_x, hopper_z, face, meta, amount in (
            ((x + 1, y, z - 5), x + 2, z - 5, 'west', 4, 1),
            ((x, y, z - 6), x, z - 7, 'south', 3, 2)):
        block = f'setblock {hopper_x} {y} {hopper_z} minecraft:hopper'
        direction = f' {meta} replace ' if legacy else f'[facing={face}]'
        size = f'count:{amount}' if version == '1.21.1' else f'Count:{amount}b'
        damage = ',Damage:0s' if legacy else ''
        yield pos, amount, block + direction + f'{{Items:[{{Slot:0b,id:{item},{size}{damage}}}]}}'


def exercise(api, path, process, world, version):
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
    devices = path + '/tracking/devices?minutes=60'
    filtered = devices + '&' + urlencode({'itemKey': key})
    rows = []

    def recorded():
        nonlocal rows
        page = api.request(filtered, envelope=True)
        rows = page['data']
        if sum(int(row['input']) for row in rows) >= sum(expected.values()):
            return page['windowEnd']

    try:
        end = until('a persisted 60-second iron flow bucket', recorded, 150)
    except CheckFailed as error:
        raise CheckFailed(f'{error}. Expected {expected}, last iron devices {rows}') from error

    require(len(rows) == len(expected), f'Expected distinct iron initiators at {expected}, got {rows}')
    catalog = {row['deviceId']: row for row in api.request(devices + f'&until={end}')}
    seen = set()
    for row in rows:
        pos = row['x'], row['y'], row['z']
        device = row['deviceId']
        require(device.isdecimal() and device not in seen and pos in expected,
                f'Unexpected iron initiator {row}, remaining locations {expected}')
        seen.add(device)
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
        require(device in catalog and all(catalog[device][field] == row[field]
                for field in ('dimension', 'x', 'y', 'z', 'side', 'type', 'name'))
                and all(int(catalog[device][field]) >= int(row[field])
                        for field in ('inputOperations', 'outputOperations')),
                f'Device catalog disagrees with iron attribution for {row}')
        history = api.request(path + f'/tracking/resources?deviceId={device}&minutes=60&sort=NAME&until={end}', envelope=True)
        counters = {field: row[field] for field in ('input', 'output', 'inputOperations', 'outputOperations')}
        require(history['activity'].get(key) == counters and any(item['itemKey'] == key for item in history['data']),
                f'Iron history for device {device} disagrees with {counters}: {history["activity"]}')
    network = api.request(path + f'/tracking/resources?minutes=60&sort=NAME&until={end}', envelope=True)
    total = network['activity'].get(key)
    require(total == {field: str(sum(int(row[field]) for row in rows))
                      for field in ('input', 'output', 'inputOperations', 'outputOperations')},
            f'Iron totals for Hydro disagree with the devices: {total}, {rows}')
    return {'itemKey': key, 'devices': rows, 'total': total}
