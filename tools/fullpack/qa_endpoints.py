"""Dedicated-server API checks on a freshly restored, disposable fixture."""

from qa_api import require, until


def _server_settings(api):
    path = '/server/settings'
    original = api.request(path)
    settings, policy = original['settings'], original['readOnly']
    require(policy['adminPasswordConfigured'] and not policy['allowNoPasswordOnLocalhost']
            and not policy['discordWebhookConfigured'] and not settings['ntfy']['host']
            and not settings['general']['checkForUpdates'] and not settings['telemetry']['enabled'],
            'Expected password authentication with external services disabled')
    require('password' not in settings['general'] and 'password' not in settings['ntfy']
            and 'webhook' not in settings['discord'], 'Server returned a secret field')
    changed = dict(settings, general=dict(settings['general'], defaultTheme='server:fullpack-missing'))
    saved = api.request(path, {'revision': original['revision'], 'settings': changed})
    try:
        require(saved['revision'] != original['revision'] and saved['settings'] == changed,
                'Theme edit did not publish a new settings revision')
        api.request(path, {'revision': original['revision'], 'settings': settings},
                    expected=409, api_status='CONFIG_CHANGED')
        require(api.request(path) == saved, 'Stale server settings overwrote the new revision')
        themes = api.request('/themes')
        require(themes['defaultTheme'] == 'builtin:default' and themes['themes'] == [],
                'Missing server theme did not fall back to the built-in theme')
    finally:
        api.request(path, {'revision': saved['revision'], 'settings': settings})
    restored = api.request(path)
    require(restored['settings'] == settings and restored['readOnly'] == policy,
            'Server settings did not round-trip')


def _tracking(api, path):
    endpoint = path + '/settings'
    original = api.request(endpoint)
    interval = original['limits']['stockSampleIntervalSeconds']['min']
    api.request(endpoint, {'name': 'Invalid', 'stockSampleIntervalSeconds': interval - 1},
                expected=400, method='PATCH', api_status='BAD_PARAM')
    require(api.request(endpoint) == original, 'Rejected patch changed grid settings')

    # A previous terminal view may already have scheduled the next sample several minutes away.
    temporary = {'name': 'Fullpack QA', 'isStorageTracked': True, 'isFlowTracked': True,
                 'stockSampleIntervalSeconds': interval}
    tracking = {'isTracked': True, 'trackMachineCrafting': True}
    saved = api.request(endpoint, {**temporary, **tracking, 'name': '  Fullpack QA  '}, method='PATCH')
    try:
        require(saved == {**original, **temporary, **tracking} and api.request(endpoint) == saved,
                'Grid tracking settings did not round-trip')
        items = api.request(path + '/items')
        stock = next((row for row in items if row['quantity'] > 0 and row['itemKey']), None)
        require(stock, 'Expected a stocked fixture ingredient')
        history = path + '/resource-history?itemKey=' + stock['itemKey'] + '&limit=20&icons=true'

        def sampled():
            result = api.request(history)
            require(result['enabled'], 'Grid history is disabled after enabling tracking')
            return [point['resource'] for point in result['points'] if point['kind'] == 'STOCK']

        samples = until('the initial fixture stock measurement', sampled)
        require(all(row['itemKey'] == stock['itemKey'] and row['quantity'] == str(stock['quantity'])
                    for row in samples), 'Filtered stock history disagrees with the fixture inventory')
    finally:
        # Keep job tracking enabled for after_craft, including across a standing-order restart.
        api.request(endpoint, {key: original[key] for key in temporary}, method='PATCH')
    require(api.request(endpoint) == {**original, **tracking}, 'Grid settings reset failed')


def _group(api, pin_path):
    groups = '/resource-pin-groups'
    api.request(groups, {'name': 'QA'})
    created = api.request('/resource-pins', envelope=True)['groups']
    require(len(created) == 1 and created[0]['name'] == 'QA', 'Missing new Home group')
    key = created[0]['groupKey']
    group_path = groups + '/' + key
    try:
        api.request(groups, {'name': 'QA'}, expected=409, api_status='GROUP_NAME_TAKEN')
        api.request(group_path, {'name': 'Renamed'}, method='PATCH')
        api.request(pin_path, {'homeGroup': {'groupKey': key}}, method='PATCH')
        snapshot = api.request('/resource-pins', envelope=True)
        require(snapshot['groups'] == [dict(created[0], name='Renamed')] and len(snapshot['data']) == 1
                and snapshot['data'][0]['homeGroupKey'] == key, 'Home group rename or assignment failed')
    finally:
        api.request(group_path, method='DELETE')
    snapshot = api.request('/resource-pins', envelope=True)
    require(snapshot['groups'] == [] and len(snapshot['data']) == 1
            and snapshot['data'][0].get('homeGroupKey') is None and snapshot['data'][0]['homeOrder'] == 0,
            'Deleting the group did not preserve its Home pin')


def _pins(api, path, product):
    pins = '/resource-pins'
    initial = api.request(pins, envelope=True)
    require(initial['data'] == [] and initial.get('groups', []) == [], 'Expected an empty fixture pin list')
    grouped = 'groups' in initial
    # Tracking changes retire the terminal snapshot used to admit newly pinned resources.
    require(any(row['itemKey'] == product and row['craftable'] and row['quantity'] == 0
                for row in api.request(path + '/items')), 'Expected an unstocked craftable to pin')
    created = api.request(path + pins, {'itemKey': product, 'placement': 'terminal'})
    require(len(created) == 1, 'Expected one new terminal pin')
    pin = created[0]
    pin_path = pins + '/' + pin['pinKey']
    try:
        require(pin['available'] and path == '/grids/' + pin['gridKey']
                and pin['itemKey'] == pin['resource']['itemKey'] == product
                and pin['terminalOrder'] == 0 and pin.get('homeOrder') is None, 'Wrong terminal pin')
        config = dict(pin['homeConfig'], rangeMillis=60000)
        api.request(pin_path, {'home': True, 'homeConfig': config}, method='PATCH')
        listing = api.request(pins + '?icons=true')
        require(len(listing) == 1 and listing[0]['pinKey'] == pin['pinKey']
                and listing[0]['terminalOrder'] == listing[0]['homeOrder'] == 0
                and listing[0]['homeConfig'] == config, 'Home pin did not retain both placements and settings')
        if grouped:
            _group(api, pin_path)
    finally:
        api.request(pin_path, method='DELETE')
    require(api.request(pins) == [], 'Deleted resource pin still present')
    return grouped


def exercise(api, path: str, product: str) -> dict:
    api.request('/auth/login', {'username': 'Admin', 'password': 'incorrect'}, expected=401, api_status='INVALID_PASSWORD')
    api.request('/auth/register', {'username': 'OfflineQA', 'password': 'unused-password'}, expected=409,
                api_status='NOT_ONLINE')
    context = api.request('/context')
    require(context['user'] == {'username': 'Admin', 'isAdmin': True} and not context['publicMode']
            and context['capabilities'] and not context['isOutdated'], 'Expected the private fixture admin session')
    _server_settings(api)
    api.request('/updates/skip', {'tag': 'invalid tag'}, expected=400, api_status='BAD_PARAM')
    pack = api.request('/icon-pack')
    require(not pack['available'] and not pack.get('hasAnimations') and pack.get('packId') is None
            and pack['width'] == pack['height'] == 0, 'Expected no client icon pack')
    pages = '/icon-packs/' + '0' * 64 + '/pages/'
    api.request(pages + 'invalid', expected=400, api_status='BAD_PARAM')
    api.request(pages + '0' * 64, expected=404, api_status='NOT_FOUND')
    api.request(path + '/crafting-history/0', expected=400, api_status='BAD_PARAM')
    api.request(path + '/crafting-history/9223372036854775807', expected=404, api_status='TRACKING_NOT_FOUND')
    _tracking(api, path)
    grouped = _pins(api, path, product)
    return {'pinGroups': 'verified' if grouped else 'unsupported on this build',
            'registration': 'offline player rejection only', 'skipUpdate': 'invalid tag rejection only',
            'iconPages': 'missing pack and invalid digest only', 'stockHistory': 'verified'}


def after_craft(api, path: str, product: str, quantity: int, automatic: int) -> dict:
    history = path + '/crafting-history'

    def completed():
        jobs = api.request(history + '?limit=100')
        if len(jobs) < 1 + automatic:
            return
        require(len(jobs) == 1 + automatic and all(
            not job['wasCancelled'] and job['finalOutput']['itemKey'] == product
            and job['finalOutput']['quantity'] == quantity for job in jobs), 'Unexpected assembly history')
        actors = sorted(actor['source'] for job in jobs for actor in job['requesters'])
        require(actors == ['STANDING_ORDER'] * automatic + ['WEB'], 'Wrong crafting history attribution')
        return next(job for job in jobs if any(actor['source'] == 'WEB' for actor in job['requesters']))

    job = until('a completed web craft in grid history', completed)
    detail = api.request(history + '/' + job['id'] + '?icons=true')
    fields = ('timeStarted', 'timeDone', 'wasCancelled', 'requesters', 'finalOutput')
    require(all(detail[key] == job[key] for key in fields), 'Crafting detail disagrees with its history entry')
    output = detail['finalOutput']
    require(0 < detail['timeStarted'] <= detail['timeDone'] and output['itemKey'] and output['quantity'] > 0,
            'Missing output or invalid timing for completed web craft')
    require(any(row['itemKey'] == output['itemKey'] and row['quantity'] >= output['quantity']
                for row in api.request(path + '/items')), 'Completed web craft output missing from inventory')
    return {'quantity': output['quantity'], 'measuredResources': len(detail['items']),
            'automatic': automatic, 'web': 1}
