const { test } = require('node:test');
const assert = require('node:assert/strict');
const { fixture, gridA, iron, poll, refreshingFixture, settleResponse, settleFrames } = require('./fixtures.cjs');

async function assertCatalogAlignment(page) {
    const panes = await page.locator('.tracking-pane:visible').all();
    assert.ok(panes.length);
    for (const pane of panes) {
        const list = await pane.locator('.catalog-list').first().boundingBox();
        const search = await pane.getByRole('searchbox').boundingBox();
        const submit = await pane.locator('.catalog-search button').boundingBox();
        assert.ok(Math.abs(search.x - list.x) < 0.1);
        assert.ok(Math.abs(submit.x + submit.width - list.x - list.width) < 0.1);
    }
}

test('Tracking stays directly above its sub-tabs when the admin navigation wraps', async (t) => {
    const { page, base, options } = await fixture(t);
    options.isAdmin = true;
    await page.addInitScript(() => localStorage.setItem('ae2web:/:ui', JSON.stringify({ language: 'pl' })));
    await page.goto(base + '#/grids/' + gridA + '/tracking');
    const tabs = page.locator('#tracking-tabs');
    await tabs.waitFor();
    await page.evaluate(() => document.fonts.ready);
    for (const width of [840, 601]) {
        await page.setViewportSize({ width, height: 844 });
        await settleFrames(page);
        const parent = await page.locator('#tracking-link').boundingBox();
        const admin = await page.locator('[data-section=admin]').boundingBox();
        assert.ok(Math.abs(admin.y - parent.y) < 1);
        for (const link of await tabs.getByRole('link').all()) {
            const box = await link.boundingBox();
            assert.ok(Math.abs(box.y - parent.y - parent.height) < 1);
        }
    }
});

test('Tracking groups network history and aligns each title with the terminal', async (t) => {
    const { page, base } = await fixture(t);
    await page.goto(base + '#/grids/' + gridA + '/items');
    const nav = page.locator('.view-tabs');
    const tracking = nav.getByRole('link', { name: 'Tracking', exact: true });
    const subtabs = nav.getByRole('group', { name: 'Tracking' });
    const heading = (name) => page.getByRole('heading', { name, exact: true, level: 2 });
    const position = (name) =>
        heading(name).evaluate((title) => {
            const text = document.createRange();
            text.selectNodeContents(title);
            const box = text.getBoundingClientRect();
            const frame = title.closest('#window').getBoundingClientRect();
            return [box.x - frame.x, box.y - frame.y];
        });
    await page.locator('#items button').first().waitFor();
    const terminal = await position('Terminal');
    assert.equal(await nav.getByRole('link', { name: 'Administration' }).count(), 0);
    assert.equal(await nav.getByRole('link', { name: /history/i }).count(), 0);
    await tracking.click();
    await subtabs.waitFor({ timeout: 3000 });
    assert.deepEqual(await subtabs.getByRole('link').allTextContents(), ['Resources', 'Devices', 'Crafting history']);
    const center = async (target) => {
        const { x, width } = await target.boundingBox();
        return x + width / 2;
    };
    await settleFrames(page);
    assert.ok(Math.abs((await center(tracking)) - (await center(subtabs))) < 1);
    for (const [tab, title] of [
        ['Resources', 'Recorded resources'],
        ['Devices', 'Devices'],
        ['Crafting history', 'Crafting history']
    ]) {
        const link = subtabs.getByRole('link', { name: tab, exact: true });
        if (tab !== 'Resources') await link.click();
        await heading(title).waitFor({ timeout: 3000 });
        assert.equal(await tracking.getAttribute('aria-current'), 'true');
        assert.equal(await link.getAttribute('aria-current'), 'page');
        const offset = await position(title);
        assert.ok(offset.every((value, i) => Math.abs(value - terminal[i]) < 0.1));
    }
    await page.setViewportSize({ width: 800, height: 844 });
    await settleFrames(page);
    const group = await subtabs.boundingBox();
    const header = await nav.boundingBox();
    assert.ok(group.x >= header.x && group.x + group.width <= header.x + header.width);
    await page.setViewportSize({ width: 390, height: 844 });
    await page.getByRole('button', { name: 'Navigation' }).click();
    assert.equal(await nav.getByRole('link', { name: /Server archive|Server settings|Database/ }).count(), 0);
    await subtabs.getByRole('link', { name: 'Resources' }).click();
    await heading('Recorded resources').waitFor();
    assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
});

test('Explorer ranks stock changes independently of flow and keeps only the ranked change in the sidebar', async (t) => {
    const { page, base } = await fixture(t);
    const observedAt = Date.now();
    let query;
    await page.route('**/tracking/resources?**', (route) => {
        query = new URL(route.request().url()).searchParams;
        const change = query.get('sort') === 'STOCK_GAIN' ? '9007199254740993' : '-12';
        return route.fulfill({
            json: {
                status: 'OK',
                data: [iron, { ...iron, itemKey: 'unknown' }, { ...iron, itemKey: 'missing' }],
                stock: {
                    iron: { quantity: '9007199254741000', observedAt, change },
                    unknown: { quantity: '2', observedAt, change: null }
                },
                activity: { iron: { input: '60', output: '120', inputOperations: '1', outputOperations: '2' } }
            }
        });
    });
    const url = base + '#/grids/' + gridA + '/tracking?sort=STOCK_GAIN';
    await page.goto(url);
    const stats = page.locator('.catalog-list .catalog-stats');
    await stats.first().waitFor();
    assert.equal(query.get('sort'), 'STOCK_GAIN');
    assert.equal(query.get('type'), 'ITEM');
    const sort = page.getByRole('combobox', { name: 'Sort by' });
    assert.deepEqual(
        await sort
            .locator('optgroup')
            .evaluateAll((groups) =>
                groups.map((group) => [group.label, ...Array.from(group.children, (option) => option.value)])
            ),
        [
            ['Stock', 'STOCK', 'STOCK_GAIN', 'STOCK_LOSS'],
            ['Flow', 'INPUT', 'OUTPUT', 'NET_GAIN', 'NET_LOSS'],
            ['Operations', 'OPERATIONS', 'INSERTS', 'EXTRACTS'],
            ['General', 'RECENT', 'NAME', 'NAME_DESC']
        ]
    );
    assert.deepEqual(await stats.first().locator('div > dd:first-of-type').allTextContents(), [
        '9,007,199,254,741,000',
        '+9,007,199,254,740,993',
        '1',
        '2'
    ]);
    assert.deepEqual(await stats.locator('.catalog-ranked dd').allTextContents(), ['+9,007,199,254,740,993', '—', '—']);
    await sort.selectOption('STOCK_LOSS');
    await stats.first().getByText('-12', { exact: true }).waitFor({ timeout: 3000 });
    await page.locator('.catalog-list a').first().click();
    const compact = page.locator('.catalog-compact a[aria-current=page]');
    await compact.waitFor();
    assert.deepEqual(await compact.locator('dd').allTextContents(), ['-12']);
    await page.goto(url + '&deviceId=42');
    await page.locator('.tracking-pane:not(.catalog-compact) .catalog-stats').first().waitFor();
    assert.equal(query.get('sort'), 'OPERATIONS');
    assert.equal(await sort.locator('option[value^=STOCK]').count(), 0);
});

test('Explorer searches across types, ranks exact net and changes the local period end', async (t) => {
    const { page, base } = await fixture(t);
    const water = { ...iron, itemKey: 'water', resourceType: 'FLUID', displayName: 'Water' };
    const queries = [];
    await page.route('**/tracking/resources?**', (route) => {
        const q = new URL(route.request().url()).searchParams;
        queries.push(q);
        return route.fulfill({
            json: {
                status: 'OK',
                data: q.get('type') === 'ITEM' ? [] : [water],
                activity: {
                    water: {
                        input: '9007199254740994',
                        output: '9007199254740993',
                        inputOperations: '2',
                        outputOperations: '3'
                    }
                },
                windowEnd: Number(q.get('until')) || Date.now()
            }
        });
    });
    const end = Date.now() - 86400000;
    await page.goto(base + '#/grids/' + gridA + '/tracking?search=water&until=' + end);
    await page.getByRole('button', { name: 'Search all types' }).click();
    await page.locator('.catalog-list').getByText('Water', { exact: true }).waitFor();
    await assertCatalogAlignment(page);
    assert.equal(queries.length, 2);
    assert.equal(queries[1].get('search'), 'water');
    assert.equal(queries[1].get('sort'), 'INSERTS');
    assert.equal(queries[1].get('until'), String(end));
    const fields = page.locator('.catalog-filters select:visible');
    await fields.first().selectOption('FLUID');
    await page.waitForURL(/type=FLUID/);
    await fields.last().selectOption('NET_GAIN');
    await page.locator('.catalog-ranked dd').filter({ hasText: /^\+1$/ }).waitFor();
    await page.getByRole('button', { name: 'Change end time' }).click();
    await page.locator('input[type=datetime-local]').fill('2025-03-04T14:35');
    const expected = await page.evaluate(() => new Date('2025-03-04T14:35').getTime());
    const applied = page.waitForRequest(
        (req) =>
            req.url().includes('/tracking/resources?') &&
            new URL(req.url()).searchParams.get('until') === String(expected)
    );
    await page.getByRole('button', { name: 'Apply', exact: true }).click();
    await applied;
    const live = page.waitForRequest(
        (req) => req.url().includes('/tracking/resources?') && !new URL(req.url()).searchParams.has('until')
    );
    await page.getByRole('link', { name: 'Return to live' }).click();
    assert.equal(new URL((await live).url()).searchParams.get('sort'), 'NET_GAIN');
});

test('A direct history link keeps its terminal return and scope when time changes', async (t) => {
    const { page, base } = await fixture(t);
    const fixed = Date.now() - 3 * 3600000;
    const opened = page.waitForResponse((r) => r.url().includes('/resource-history?'));
    await page.goto(base + '#/grids/' + gridA + '/tracking/iron?until=' + fixed);
    const period = page.locator('.tracking-view').getByRole('combobox', { name: 'Period' });
    await period.waitFor();
    assert.equal(new URL((await opened).url()).searchParams.get('until'), String(fixed));
    const next = page.waitForRequest((r) => r.url().includes('/resource-history?'));
    await period.selectOption('604800000');
    assert.equal(new URL((await next).url()).searchParams.get('until'), String(fixed));
    assert.equal(new URLSearchParams(page.url().split('?')[1]).get('until'), String(fixed));
    await page.getByRole('link', { name: 'Return to live' }).click();
    await page.waitForURL((u) => !u.hash.includes('until='));
    assert.equal(await page.locator('.tracking-catalog .catalog-compact:visible').count(), 0);
    assert.equal(
        await page.locator('.tracking-view .tracking-back').getAttribute('href'),
        '#/grids/' + gridA + '/items'
    );
});

test('Explorer reports unassigned flow even with no visible devices and never links it', async (t) => {
    const { page, base } = await fixture(t);
    await page.route('**/tracking/devices?**', (route) =>
        route.fulfill({
            json: {
                status: 'OK',
                data: [],
                unattributed: { input: '24', output: '0', inputOperations: '7', outputOperations: '3' },
                windowEnd: Date.now()
            }
        })
    );
    await page.goto(base + '#/grids/' + gridA + '/tracking?devices=1&itemKey=water');
    const row = page.locator('.catalog-unattributed');
    await row.waitFor();
    assert.match(await row.innerText(), /Unattributed/);
    assert.match(await row.innerText(), /24/);
    assert.match(await row.innerText(), /10/);
    assert.equal(await row.locator('a,button').count(), 0);
});

test('Explorer explains when live recording is off and offers network settings', async (t) => {
    const { page, base, options } = await fixture(t);
    options.grids = [
        {
            key: gridA,
            name: 'Factory',
            isOwned: true,
            cpuCount: 2,
            owner: 'Alpha',
            accessSources: {},
            isStorageTracked: false,
            isFlowTracked: false,
            deviceFlowTracked: false
        }
    ];
    const data = [];
    await page.route('**/tracking/resources?**', (route) => route.fulfill({ json: { status: 'OK', data } }));
    await page.goto(base + '#/grids/' + gridA + '/tracking');
    const notice = page.locator('.tracking-pane .history-status');
    await notice.getByText(/recording is off/i).waitFor({ timeout: 3000 });
    assert.equal(
        await notice.getByRole('link', { name: 'Network settings' }).getAttribute('href'),
        '#/grids/' + gridA + '/settings'
    );
    data.push(iron);
    await page.reload();
    await page.locator('.catalog-list').getByText('Iron Ingot', { exact: true }).waitFor();
    assert.match(await page.locator('.tracking-pane:visible').innerText(), /recording is off/i);
});

test('Device discovery distinguishes disabled, empty and inactive networks', async (t) => {
    const { page, base, options } = await fixture(t);
    const grid = {
        key: gridA,
        name: 'Factory',
        isOwned: true,
        cpuCount: 2,
        owner: 'Alpha',
        accessSources: {},
        isStorageTracked: true,
        isFlowTracked: true,
        deviceFlowTracked: false
    };
    options.grids = [grid];
    let hasDeviceHistory = false;
    await page.route('**/tracking/devices?**', (route) =>
        route.fulfill({ json: { status: 'OK', data: [], hasDeviceHistory, windowEnd: Date.now() } })
    );
    await page.goto(base + '#/grids/' + gridA + '/tracking?devices=1');
    const status = page.locator('.tracking-pane:visible .history-status');
    await status.getByText(/Device recording is off/).waitFor();
    grid.deviceFlowTracked = true;
    await page.reload();
    await status.getByText(/No saved device history/).waitFor({ timeout: 3000 });
    assert.equal(await status.getByRole('link').count(), 0);
    hasDeviceHistory = true;
    await page.reload();
    await status.getByText(/No devices recorded in this period/).waitFor();
    await status.getByRole('button', { name: 'Change period' }).click();
    assert.equal(
        await page.getByRole('combobox', { name: 'Period' }).evaluate((el) => el === document.activeElement),
        true
    );
});

test('Tracking finds a historical resource absent from the terminal and preserves the search on Back', async (t) => {
    const { page, base, options } = await fixture(t);
    const archived = { ...iron, itemKey: 'archived', displayName: 'Archived Coil', registryPath: 'archived_coil' };
    options.itemsA = [];
    options.resourceHistory = {
        baseline: null,
        points: [
            {
                kind: 'STOCK',
                observedAt: Date.now(),
                generation: '1',
                resource: { ...archived, quantity: '0' },
                input: '0',
                output: '0',
                inputOperations: '0',
                outputOperations: '0',
                flowFrom: null
            }
        ],
        complete: true,
        enabled: true,
        truncated: false
    };
    let coilQueries = 0;
    await page.route('**/tracking/resources?**', (route) => {
        if (new URL(route.request().url()).searchParams.get('search') === 'coil') coilQueries++;
        return route.fulfill({
            json: {
                status: 'OK',
                data: new URL(route.request().url()).searchParams.get('search') === 'coil' ? [archived] : [iron],
                nextAfter: null
            }
        });
    });
    await page.goto(`${base}#/grids/${gridA}/settings`);
    await page.getByRole('link', { name: 'Tracking', exact: true }).click();
    const search = page.getByRole('searchbox');
    await search.fill('coil');
    await search.press('Enter');
    await page.getByRole('link', { name: /Archived Coil/ }).click();
    await page.locator('.tracking-view').getByRole('heading', { name: 'Archived Coil' }).waitFor();
    const tabs = page.getByRole('group', { name: 'Tracking', exact: true });
    assert.equal(await tabs.getByRole('link', { name: 'Resources' }).getAttribute('aria-current'), 'page');
    const sidebar = page.getByRole('region', { name: 'Recorded resources' });
    await sidebar.locator('a[aria-current=page]').filter({ hasText: 'Archived Coil' }).waitFor();
    assert.equal(await search.inputValue(), 'coil');
    assert.equal(coilQueries, 1, 'Selecting a chart should not rerun its catalog query');
    await page.locator('.tracking-view canvas').waitFor();
    await search.fill('iron');
    await search.press('Enter');
    await sidebar.getByRole('link', { name: /Iron Ingot/ }).waitFor();
    assert.ok(await page.locator('.tracking-view').isVisible());
    await page.goBack();
    await sidebar.getByRole('link', { name: /Archived Coil/ }).waitFor();
    await page.locator('.tracking-view').getByRole('link', { name: '← Resources' }).click();
    await page.getByRole('link', { name: /Archived Coil/ }).waitFor();
    assert.equal(await search.inputValue(), 'coil');
    assert.equal(
        options.requests.some((request) => request.path.endsWith('/items')),
        false
    );
});

test('an archived flow-only resource can be viewed beyond the last 24 hours', async (t) => {
    const { page, base } = await fixture(t);
    const observedAt = Date.now() - 3 * 86400000;
    const point = {
        kind: 'FLOW',
        observedAt,
        flowFrom: observedAt - 60000,
        generation: '1',
        resource: { ...iron, quantity: '0' },
        input: '0',
        output: '12345',
        inputOperations: '0',
        outputOperations: '1'
    };
    await page.route('**/resource-history?**', (route) => {
        const from = Number(new URL(route.request().url()).searchParams.get('from'));
        return route.fulfill({
            json: {
                status: 'OK',
                data: {
                    points: from <= observedAt ? [point] : [],
                    baseline: null,
                    complete: true,
                    enabled: false,
                    truncated: false
                }
            }
        });
    });
    await page.goto(`${base}#/grids/${gridA}/tracking/iron`);
    await page.getByRole('combobox', { name: 'Period' }).selectOption('604800000');
    await page.locator('.tracking-view').getByRole('heading', { name: iron.displayName }).waitFor();
    assert.equal(await page.locator('.tracking-view .tracking-totals [aria-label="12,345"]').count(), 1);
});

test('Tracking distinguishes incoming volume from insertion frequency and scrolls only the results', async (t) => {
    const { page, base } = await fixture(t);
    const bulk = { ...iron, itemKey: 'bulk', displayName: 'Bulk transfer' };
    const frequent = { ...iron, itemKey: 'frequent', displayName: 'Frequent transfer' };
    const inactive = Array.from({ length: 36 }, (_, i) => ({
        ...iron,
        itemKey: 'old' + i,
        displayName: 'Archived ' + i
    }));
    await page.route('**/tracking/resources?**', (route) => {
        const params = new URL(route.request().url()).searchParams;
        if (['INPUT', 'OUTPUT', 'STOCK'].includes(params.get('sort')) && !params.has('type'))
            return route.fulfill({ status: 400, json: { status: 'BAD_PARAM', data: null } });
        const first = params.get('sort') === 'INSERTS' ? [frequent, bulk] : [bulk, frequent];
        return route.fulfill({
            json: {
                status: 'OK',
                data: [...first, ...inactive],
                nextAfter: null,
                windowEnd: Date.now(),
                stock: { bulk: { quantity: '0', observedAt: Date.UTC(2026, 0, 1) } },
                activity: {
                    bulk: { input: '3840', output: '0', inputOperations: '60', outputOperations: '0' },
                    frequent: { input: '600', output: '0', inputOperations: '600', outputOperations: '0' }
                }
            }
        });
    });
    await page.goto(base + '#/grids/' + gridA + '/tracking');
    const results = page.getByRole('region', { name: 'Recorded resources' });
    const first = results.getByRole('link').first();
    await first.waitFor();
    assert.match(await first.innerText(), /Bulk transfer/);
    assert.match(await first.innerText(), /\b64\b/);
    const stock = (link) => link.getByRole('definition').first();
    assert.equal(await stock(first).innerText(), '0');
    assert.equal(await stock(results.getByRole('link', { name: /Frequent transfer/ })).innerText(), '—');
    assert.equal(await first.locator('time').getAttribute('datetime'), '2026-01-01T00:00:00.000Z');
    const type = page.getByRole('combobox', { name: 'Resource type' });
    assert.equal(await type.inputValue(), 'ITEM');
    await type.selectOption('');
    await page.waitForURL(/sort=INSERTS/);
    assert.equal(await type.inputValue(), '');
    await results.getByRole('link').first().filter({ hasText: 'Frequent transfer' }).waitFor();
    assert.deepEqual(await first.locator('.catalog-stats dd').allTextContents(), ['—', '10', '10', '0']);
    const archived = results.getByRole('link', { name: /Archived 20/ });
    await archived.scrollIntoViewIfNeeded();
    const offset = await results.evaluate((el) => el.scrollTop);
    assert.ok(offset > 0);
    await archived.click();
    await page.locator('.catalog-compact a[aria-current=page]').waitFor();
    await assertCatalogAlignment(page);
    await page.locator('.tracking-view .tracking-back').click();
    await archived.waitFor();
    assert.equal(await results.evaluate((el) => el.scrollTop), offset);
    for (const width of [1280, 390]) {
        await page.setViewportSize({ width, height: 800 });
        const box = await results.boundingBox();
        assert.ok(box.height > 100 && box.y + box.height <= 801);
        assert.ok(
            await results.evaluate((el) => {
                el.scrollTop = 400;
                return el.scrollTop > 0 && document.documentElement.scrollWidth <= innerWidth && window.scrollY === 0;
            })
        );
    }
});

test('Tracking ranks known initiators, scopes resources and keeps the grid chart separate', async (t) => {
    const { page, base, options } = await fixture(t);
    const deviceId = '9007199254740993';
    const windowEnd = Date.now();
    const device = {
        deviceId,
        dimension: 'Overworld',
        x: -12,
        y: 62,
        z: 8,
        side: 'NONE',
        type: 'Interface',
        name: 'Ore depot ' + 'X'.repeat(90),
        inputOperations: '9007199254740993',
        outputOperations: '2',
        input: null,
        output: null
    };
    const queries = [];
    await page.route('**/tracking/devices?**', (route) => {
        const query = new URL(route.request().url()).searchParams;
        queries.push(query);
        const row =
            query.get('itemKey') === iron.itemKey ? { ...device, side: 'NORTH', input: '23456', output: '7' } : device;
        return route.fulfill({
            json: {
                status: 'OK',
                data: query.has('itemKey')
                    ? [row, { ...row, deviceId: '1234', x: 42, side: 'WEST', input: '3', inputOperations: '1' }]
                    : [row],
                windowEnd,
                nextAfter: query.has('after') ? null : deviceId
            }
        });
    });
    let resources;
    await page.route('**/tracking/resources?**', (route) => {
        resources = new URL(route.request().url()).searchParams;
        return route.fulfill({ json: { status: 'OK', data: [iron], windowEnd, nextAfter: null } });
    });
    await page.goto(base + '#/grids/' + gridA + '/tracking?minutes=15&search=iron');
    const catalog = page.locator('.tracking-catalog');
    const open = (name) => catalog.getByRole('link', { name, exact: true }).click();
    const tabs = page.locator('#tracking-tabs');
    await tabs.getByRole('link', { name: 'Devices', exact: true }).click();
    const row = catalog
        .locator('.tracking-pane')
        .getByRole('link', { name: /Ore depot/ })
        .first();
    await row.waitFor();
    await assertCatalogAlignment(page);
    const updated = await catalog.locator('.catalog-refreshed').boundingBox();
    const back = await catalog.locator('.tracking-controls .tracking-back').boundingBox();
    assert.ok(back.x - updated.x - updated.width < 20);
    assert.match(await row.innerText(), /9,007,199,254,740,995/);
    assert.doesNotMatch(await row.innerText(), /NONE|Units/);
    assert.equal(queries[0].get('minutes'), '15');
    assert.equal(queries[0].has('type') || queries[0].has('itemKey'), false);
    assert.equal(await catalog.getByRole('combobox', { name: 'Sort by' }).locator('optgroup').count(), 0);
    await catalog.getByRole('searchbox').fill('depot');
    await catalog.getByRole('combobox', { name: 'Sort by' }).selectOption('EXTRACTS');
    await page.waitForURL(/sort=EXTRACTS/);
    await open('Next page');
    await catalog.getByRole('link', { name: 'First page' }).waitFor();
    await row.waitFor();
    assert.equal(queries.at(-1).get('until'), String(windowEnd));
    assert.equal(queries.at(-1).get('after'), deviceId);
    assert.equal(queries.at(-1).get('search'), 'depot');
    await row.click();
    const resource = catalog.locator('.catalog-list').getByRole('link', { name: /Iron Ingot/ });
    await resource.waitFor();
    assert.equal(resources.get('deviceId'), deviceId);
    assert.equal(resources.get('sort'), 'EXTRACTS');
    assert.equal(resources.get('until'), String(windowEnd));
    assert.equal(await resource.getByRole('definition').count(), 4);
    const deviceList = catalog.getByRole('region', { name: 'Devices' });
    await deviceList.locator('a[aria-current=page]').waitFor();
    await assertCatalogAlignment(page);
    assert.equal(await catalog.locator('.catalog-compact:visible').getByRole('searchbox').inputValue(), 'depot');
    await resource.click();
    const chart = page.locator('.tracking-view');
    await chart.getByText(/Grid-wide totals/).waitFor();
    await chart.getByRole('link', { name: /Ore depot.*NORTH/ }).waitFor();
    assert.equal(queries.at(-1).get('until'), String(windowEnd));
    const deviceHistory = options.requests.find((r) => r.path.endsWith('/resource-history'));
    assert.equal(new URLSearchParams(deviceHistory.query).get('until'), String(windowEnd));
    const parent = new URLSearchParams((await tabs.getByText('Devices').getAttribute('href')).split('?')[1]);
    assert.equal(parent.get('search'), 'depot');
    assert.equal(parent.get('sort'), 'EXTRACTS');
    assert.equal(parent.get('after'), deviceId);
    await chart.getByRole('link', { name: '← Device resources' }).click();
    await chart.waitFor({ state: 'hidden' });
    await resource.waitFor();
    const periodOnDevice = catalog
        .locator('.tracking-pane:not(.catalog-compact):visible')
        .getByRole('combobox', { name: 'Period' });
    await periodOnDevice.selectOption('60');
    await page.waitForURL((u) => !new URLSearchParams(u.hash.split('?')[1]).has('minutes'));
    await deviceList.locator('a[aria-current=page]').waitFor();
    assert.equal(queries.at(-1).has('after'), false);
    assert.equal(
        new URLSearchParams((await tabs.getByText('Devices').getAttribute('href')).split('?')[1]).has('after'),
        false
    );
    await open('← Devices');
    await catalog.locator('.catalog-compact:visible').waitFor({ state: 'hidden' });
    await row.waitFor();
    assert.equal(await catalog.getByRole('searchbox').inputValue(), 'depot');
    await open('← Resources');
    await resource.waitFor();
    assert.equal(await catalog.getByRole('searchbox').inputValue(), 'iron');
    await resource.click();
    await chart.getByRole('combobox', { name: 'Period' }).selectOption('86400000');
    const ranked = chart.getByRole('link', { name: /Ore depot.*NORTH/ });
    await ranked.waitFor();
    assert.match(await ranked.innerText(), /-12, 62, 8/);
    const other = chart.getByRole('link', { name: /Ore depot.*WEST/ });
    assert.match(await other.innerText(), /42, 62, 8/);
    assert.match(await other.getAttribute('href'), /deviceId=1234/);
    assert.match(await ranked.innerText(), /23,456/);
    for (const width of [1280, 390]) {
        await page.setViewportSize({ width, height: 800 });
        if (width === 390) {
            assert.equal(await catalog.locator('.catalog-compact:visible').count(), 0);
            await catalog.getByRole('button', { name: 'Change resource' }).click();
        }
        await assertCatalogAlignment(page);
        const list = await catalog.locator('.catalog-compact:visible').boundingBox();
        const detail = await catalog.locator('.tracking-detail').boundingBox();
        assert.ok(width === 1280 ? list.x + list.width <= detail.x : list.y + list.height <= detail.y);
        assert.ok(detail.height > 200 && detail.y + detail.height <= 801);
        assert.ok(await catalog.locator('.tracking-detail').evaluate((el) => el.scrollWidth <= el.clientWidth));
    }
    const detailScroll = catalog.locator('.tracking-detail');
    await chart.getByRole('button', { name: 'Devices', exact: true }).click();
    assert.ok(await chart.locator('.tracking-breakdown').evaluate((el) => el.contains(document.activeElement)));
    await ranked.scrollIntoViewIfNeeded();
    const chartOffset = await detailScroll.evaluate((el) => el.scrollTop);
    assert.ok(chartOffset > 0);
    const historyCount = () => options.requests.filter((r) => r.path.endsWith('/resource-history')).length;
    const before = [historyCount(), queries.length];
    const search = catalog.getByRole('searchbox');
    await search.fill('ingot');
    await search.press('Enter');
    await page.waitForURL(/search=ingot/);
    await resource.waitFor();
    assert.deepEqual([historyCount(), queries.length], before);
    assert.equal(await detailScroll.evaluate((el) => el.scrollTop), chartOffset);
    await catalog.getByRole('button', { name: 'Change resource' }).click();
    await ranked.click();
    await chart.waitFor({ state: 'hidden' });
    await resource.waitFor();
    assert.equal(resources.get('sort'), 'OPERATIONS');
    assert.equal(resources.has('originLabel'), false);
    assert.ok(await catalog.locator('.catalog-origin').isVisible());
    const original = new URLSearchParams((await tabs.getByText('Resources').getAttribute('href')).split('?')[1]);
    assert.equal(original.get('search'), 'ingot');
    assert.equal(original.get('until'), String(windowEnd));
    await open('← Iron Ingot');
    await ranked.waitFor();
    assert.equal(new URLSearchParams(page.url().split('?')[1]).get('until'), String(windowEnd));
    assert.equal(await detailScroll.evaluate((el) => el.scrollTop), chartOffset);
    await chart.getByRole('link', { name: 'View all' }).click();
    await row.waitFor();
    assert.equal(queries.at(-1).get('itemKey'), iron.itemKey);
    assert.equal(queries.at(-1).get('minutes'), '1440');
    assert.match(await row.innerText(), /NORTH/);
    assert.match(await row.innerText(), /23,456/);
    for (const width of [1280, 390]) {
        await page.setViewportSize({ width, height: 800 });
        assert.ok(
            await catalog.evaluate(
                (el) =>
                    document.documentElement.scrollWidth <= innerWidth &&
                    Array.from(el.querySelectorAll('.terminal-scroll, form')).every(
                        (node) => node.scrollWidth <= node.clientWidth
                    )
            )
        );
    }
    await open('← Iron Ingot');
    assert.equal(await chart.getByRole('combobox', { name: 'Period' }).inputValue(), '86400000');
    assert.equal(
        options.requests.some((request) => request.path.endsWith('/items')),
        false
    );
});

test('Polish mobile catalog links to known initiators without inferring zero activity', async (t) => {
    const { page, base } = await fixture(t);
    await page.setViewportSize({ width: 360, height: 720 });
    await page.addInitScript(() =>
        localStorage.setItem('ae2web:/:ui', JSON.stringify({ language: 'pl', autoRefresh: false }))
    );
    const windowEnd = Date.now();
    const itemKey = 'stable/key?variant=1&damage=0';
    await page.route('**/tracking/resources?**', (route) =>
        route.fulfill({ json: { status: 'OK', data: [{ ...iron, itemKey }], windowEnd } })
    );
    let query;
    await page.route('**/tracking/devices?**', (route) => {
        query = new URL(route.request().url()).searchParams;
        return route.fulfill({ json: { status: 'OK', data: [], windowEnd } });
    });
    await page.goto(base + '#/grids/' + gridA + '/tracking');
    const catalog = page.locator('.tracking-catalog');
    await catalog.getByRole('link', { name: 'Pokaż urządzenia' }).click();
    await catalog.getByText(/Brak zarejestrowanych urządzeń/).waitFor();
    assert.equal(query.get('itemKey'), itemKey);
    assert.equal(query.get('until'), String(windowEnd));
    assert.equal(query.get('sort'), 'OPERATIONS');
    assert.equal(query.has('back') || query.has('scopeLabel'), false);
    assert.equal(await catalog.getByRole('definition').count(), 0);
    assert.equal(await catalog.getByRole('combobox').count(), 2);
    assert.ok(
        await catalog.evaluate(
            (el) => el.scrollWidth <= el.clientWidth && document.documentElement.scrollWidth <= innerWidth
        )
    );
});

test('archive discovers addon types outside the page and keeps exact IDs through paging', async (t) => {
    const { page, base, options } = await fixture(t);
    options.isAdmin = true;
    const addonType = { id: 'Addon:energy+flux', label: 'Energy' };
    let query;
    await page.route('**/tracking/resources?**', (route) => {
        query = new URL(route.request().url()).searchParams;
        const flux = { ...iron, resourceType: 'OTHER', addonType, displayName: 'Flux' };
        return route.fulfill({
            json: {
                status: 'OK',
                data: [query.has('addonType') ? flux : { ...iron, resourceType: 'OTHER', displayName: 'Legacy' }],
                addonTypes: [addonType],
                nextAfter: query.has('after') ? null : '23'
            }
        });
    });
    await page.goto(base + '#/archive/' + gridA + '/tracking');
    const catalog = page.locator('.tracking-catalog');
    await catalog.getByText('Legacy').first().waitFor();
    const type = catalog.getByRole('combobox', { name: 'Resource type' });
    await type.selectOption({ label: 'Energy' }, { timeout: 3000 });
    await catalog.getByText('Flux').first().waitFor();
    assert.equal(query.get('type'), 'OTHER');
    assert.equal(query.get('addonType'), addonType.id);
    await catalog.getByRole('link', { name: 'Next page' }).click();
    await page.waitForURL(/after=23/);
    await page.reload();
    await catalog.getByText('Flux').first().waitFor();
    assert.equal(await type.locator('option:checked').innerText(), 'Energy');
    await type.selectOption('OTHER');
    await catalog.getByText('Legacy').first().waitFor();
    assert.equal(query.has('addonType'), false);
    assert.equal(query.has('after'), false);
});

test('archive filters and paging remain anchored to the last measurement', async (t) => {
    const { page, base, options } = await fixture(t);
    options.isAdmin = true;
    const until = Date.now() - 3 * 86400000;
    await page.route('**/tracking/resources?**', (route) =>
        route.fulfill({
            json: { status: 'OK', data: [iron], windowEnd: until, nextAfter: null }
        })
    );
    await page.goto(base + '#/archive/' + gridA + '/tracking?after=abc&until=' + until);
    const catalog = page.locator('.tracking-catalog');
    await catalog.getByRole('link', { name: 'First page' }).click();
    await page.waitForURL((url) => !url.hash.includes('after='));
    const check = () => assert.equal(new URLSearchParams(page.url().split('?')[1]).get('until'), String(until));
    check();
    await catalog.getByRole('combobox', { name: 'Period' }).selectOption('15');
    await page.waitForURL(/minutes=15/);
    check();
    const search = catalog.getByRole('searchbox');
    await search.fill('iron');
    await search.press('Enter');
    await page.waitForURL(/search=iron/);
    check();
    const tabs = page.locator('.archive-context');
    await tabs.getByText('Devices').click();
    await page.waitForURL(/devices=1/);
    check();
    await tabs.getByText('Resources').click();
    await tabs.locator('a[aria-current=page]').filter({ hasText: 'Resources' }).waitFor();
    assert.equal(await search.inputValue(), 'iron');
    await page.waitForURL((url) => !url.hash.includes('devices=1'));
    check();
    assert.equal(await catalog.getByRole('combobox', { name: 'Sort by' }).inputValue(), 'NAME');
});

test('A new live chart window replaces a still pending device breakdown', async (t) => {
    const { page, base } = await fixture(t);
    const ends = [];
    const first = Promise.withResolvers();
    await page.route('**/tracking/devices?**', (route) => {
        const windowEnd = Number(new URL(route.request().url()).searchParams.get('until'));
        ends.push(windowEnd);
        if (ends.length === 1) {
            first.resolve();
            return;
        }
        return route.fulfill({
            json: {
                status: 'OK',
                data: [],
                windowEnd,
                unattributed: { input: '42', output: '0', inputOperations: '1', outputOperations: '0' }
            }
        });
    });
    const firstHistory = page.waitForRequest((req) => req.url().includes('/resource-history?'));
    await page.goto(base + '#/grids/' + gridA + '/tracking/iron');
    await settleResponse(page, await firstHistory);
    await first.promise;
    await page.clock.fastForward(5000);
    const newer = page.waitForRequest((req) => req.url().includes('/resource-history?'));
    await page.locator('#refresh').click();
    const latest = await newer;
    await settleResponse(page, latest);
    await page.locator('.tracking-breakdown .catalog-unattributed').getByText('42').waitFor();
    assert.equal(ends.length, 2);
    assert.ok(ends[1] > ends[0]);
    assert.equal(ends[1], Number(new URL(latest.url()).searchParams.get('until')));
});

test('Tracking retries failed lists and restores the open chart after discovery loses the grid', async (t) => {
    const { page, base, options } = await refreshingFixture(t);
    const busy = { status: 503, json: { status: 'SERVER_BUSY', data: null } };
    const end = Date.now() - 3600000;
    options.resourceHistory.points = [
        {
            kind: 'STOCK',
            observedAt: end,
            generation: '1',
            resource: { ...iron, quantity: '42' },
            input: '0',
            output: '0',
            flowFrom: null
        }
    ];
    let catalogs = 0;
    let devices = 0;
    await page.route('**/tracking/resources?**', (route) =>
        route.fulfill(++catalogs === 1 ? busy : { json: { status: 'OK', data: [iron] } })
    );
    await page.route('**/tracking/devices?**', (route) => {
        return route.fulfill(++devices === 1 ? busy : { json: { status: 'OK', data: [] } });
    });
    const refresh = async () => settleResponse(page, await poll(page));
    const chart = page.locator('.tracking-view');
    const history = chart.locator('canvas');
    const initiators = chart.getByText(/No devices recorded/);
    const resource = page.getByRole('link', { name: /Iron Ingot/ });
    await page.goto(base + '#/grids/' + gridA + '/tracking/iron?catalog=1&until=' + end);
    await history.waitFor();
    await chart.getByText(/server is busy/).waitFor();
    const reads = () => options.requests.filter((r) => r.path.endsWith('/resource-history')).length;
    assert.deepEqual([reads(), devices], [1, 1]);
    await refresh();
    await resource.waitFor();
    await initiators.waitFor();
    await page.route('**/api/grids', (route) => route.fulfill(busy), { times: 1 });
    for (const missing of [false, true]) {
        options.empty = missing;
        await refresh();
        await resource.waitFor({ state: 'hidden' });
        await initiators.waitFor({ state: 'hidden' });
        await history.waitFor({ state: 'hidden' });
        assert.doesNotMatch(await chart.innerText(), /No history has been recorded/);
        const before = reads();
        options.empty = false;
        await refresh();
        await refresh();
        await resource.waitFor();
        await history.waitFor();
        await initiators.waitFor();
        assert.equal(reads(), before + 1);
    }
    assert.equal(catalogs, 4);
    assert.equal(devices, 4);
});

test('Tracking keeps the fixed end across sidebar selections, browser Back and reload until returning live', async (t) => {
    const { page, base, options } = await fixture(t);
    const end = Date.now() - 3 * 3600000;
    const queries = [];
    await page.route('**/tracking/resources?**', (route) =>
        route.fulfill({
            json: { status: 'OK', data: [iron, { ...iron, itemKey: 'coil', displayName: 'Coil' }], windowEnd: end }
        })
    );
    await page.route('**/tracking/devices?**', (route) => {
        queries.push(new URL(route.request().url()).searchParams);
        return route.fulfill({ json: { status: 'OK', data: [], windowEnd: end } });
    });
    await page.goto(base + '#/grids/' + gridA + '/tracking?after=15&until=' + end);
    await page.locator('.tracking-catalog').getByRole('combobox', { name: 'Period' }).selectOption('15');
    await page.waitForURL(/minutes=15/);
    assert.equal(new URLSearchParams(page.url().split('?')[1]).get('until'), String(end));
    const chart = page.locator('.tracking-view');
    const period = chart.getByRole('combobox', { name: 'Period' });
    const history = () =>
        new URLSearchParams(options.requests.filter((r) => r.path.endsWith('/resource-history')).at(-1).query);
    const loaded = async () => {
        await chart.getByText(/No devices recorded/).waitFor();
        await chart
            .getByText(/No history has been recorded/)
            .first()
            .waitFor();
        assert.equal(queries.at(-1).get('until'), history().get('until'));
    };
    for (const name of [/Iron Ingot/, /Coil/]) {
        await page.getByRole('link', { name }).click();
        await loaded();
        assert.equal(history().get('until'), String(end));
    }
    await period.selectOption('86400000');
    await loaded();
    await chart.getByRole('link', { name: 'View all' }).click();
    await page.waitForURL(/devices=1/);
    await page.goBack();
    await loaded();
    assert.equal(await period.inputValue(), '86400000');
    await page.reload();
    await loaded();
    assert.equal(await period.inputValue(), '86400000');
    assert.equal(history().get('until'), String(end));
    await page.locator('.tracking-controls time[datetime="' + new Date(end).toISOString() + '"]').waitFor();
    const currentRequest = page.waitForRequest(
        (request) =>
            request.url().includes('/resource-history?') &&
            Number(new URL(request.url()).searchParams.get('until')) > end
    );
    await page.getByRole('link', { name: 'Return to live' }).click();
    await currentRequest;
    await loaded();
    assert.ok(Number(history().get('until')) > end);
    assert.doesNotMatch(page.url(), /until=|after=/);
});

test('expired resource and device cursors restart at the same end and explain the change', async (t) => {
    const { page, base } = await fixture(t);
    const end = Date.now() - 3600000;
    for (const list of ['resources', 'devices']) {
        const queries = [];
        await page.route('**/tracking/' + list + '?**', (route) => {
            const query = new URL(route.request().url()).searchParams;
            queries.push(query);
            return route.fulfill(
                query.has('after')
                    ? { status: 409, json: { status: 'STALE_CURSOR', data: null } }
                    : { json: { status: 'OK', data: [], windowEnd: end } }
            );
        });
        await page.goto(
            base +
                '#/grids/' +
                gridA +
                '/tracking?after=123&sort=INSERTS&search=ore&until=' +
                end +
                (list === 'devices' ? '&devices=1' : '')
        );
        await page.waitForURL((url) => !url.hash.includes('after='));
        await page.getByText(/returned to the first page/i).waitFor();
        await page
            .locator('.tracking-catalog')
            .getByText(/No results for “ore”/)
            .waitFor();
        assert.equal(queries.length, 2);
        queries[0].delete('after');
        assert.equal(String(queries[1]), String(queries[0]));
    }
});
