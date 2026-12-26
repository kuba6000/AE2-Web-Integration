const { test } = require('node:test');
const assert = require('node:assert/strict');
const { fixture, gridA, iron } = require('./fixtures.cjs');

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
    await page.getByRole('link', { name: 'Tracking', exact: true }).click({ timeout: 4000 });
    const search = page.getByRole('searchbox');
    await search.fill('coil');
    await search.press('Enter');
    await page.getByRole('link', { name: /Archived Coil/ }).click();
    await page.locator('.tracking-view').getByRole('heading', { name: 'Archived Coil' }).waitFor();
    const tabs = page.getByRole('navigation', { name: 'Tracking', exact: true });
    assert.deepEqual(await tabs.getByRole('link').allTextContents(), ['Resources', 'Devices']);
    const sidebar = page.getByRole('region', { name: 'Recorded resources' });
    await sidebar.locator('a[aria-current=page]').filter({ hasText: 'Archived Coil' }).waitFor({ timeout: 3000 });
    assert.equal(await search.inputValue(), 'coil');
    assert.equal(coilQueries, 1, 'Selecting a chart should not rerun its catalog query');
    await page.locator('.tracking-view canvas').waitFor({ timeout: 3000 });
    await search.fill('iron');
    await search.press('Enter');
    await sidebar.getByRole('link', { name: /Iron Ingot/ }).waitFor({ timeout: 3000 });
    assert.ok(await page.locator('.tracking-view').isVisible());
    await page.goBack();
    await sidebar.getByRole('link', { name: /Archived Coil/ }).waitFor({ timeout: 3000 });
    await page
        .locator('.tracking-view')
        .getByRole('link', { name: /Tracking/ })
        .click({ timeout: 3000 });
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
    await page.getByRole('combobox', { name: 'Period' }).selectOption('604800000', { timeout: 3000 });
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
    await first.waitFor({ timeout: 2500 });
    assert.match(await first.innerText(), /Bulk transfer/);
    assert.match(await first.innerText(), /\b64\b/);
    const stock = (link) => link.getByRole('definition').first();
    assert.equal(await stock(first).innerText(), '0');
    assert.equal(await stock(results.getByRole('link', { name: /Frequent transfer/ })).innerText(), '—');
    assert.equal(await first.locator('time').getAttribute('datetime'), '2026-01-01T00:00:00.000Z');
    await page.getByRole('combobox', { name: 'Sort by', exact: true }).selectOption('INSERTS');
    await results.getByRole('link').first().filter({ hasText: 'Frequent transfer' }).waitFor();
    const archived = results.getByRole('link', { name: /Archived 20/ });
    await archived.scrollIntoViewIfNeeded();
    const offset = await results.evaluate((el) => el.scrollTop);
    assert.ok(offset > 0);
    await archived.click();
    await page.locator('.tracking-view .tracking-back').click({ timeout: 3000 });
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
    const open = (name) => catalog.getByRole('link', { name, exact: true }).click({ timeout: 3000 });
    await open('Devices');
    const row = catalog
        .locator('.tracking-pane')
        .getByRole('link', { name: /Ore depot/ })
        .first();
    await row.waitFor({ timeout: 3000 });
    assert.match(await row.innerText(), /9,007,199,254,740,995/);
    assert.doesNotMatch(await row.innerText(), /NONE|Units/);
    assert.equal(queries[0].get('minutes'), '15');
    assert.equal(queries[0].has('type') || queries[0].has('itemKey'), false);
    await catalog.getByRole('searchbox').fill('depot');
    await catalog.getByRole('combobox', { name: 'Sort by' }).selectOption('EXTRACTS');
    await page.waitForURL(/sort=EXTRACTS/);
    await open('Next page');
    await catalog.getByRole('link', { name: 'First page' }).waitFor({ timeout: 3000 });
    await row.waitFor();
    assert.equal(queries.at(-1).get('until'), String(windowEnd));
    assert.equal(queries.at(-1).get('after'), deviceId);
    assert.equal(queries.at(-1).get('search'), 'depot');
    await row.click();
    const resource = catalog.getByRole('link', { name: /Iron Ingot/ });
    await resource.waitFor();
    assert.equal(resources.get('deviceId'), deviceId);
    assert.equal(resources.get('sort'), 'EXTRACTS');
    assert.equal(resources.get('until'), String(windowEnd));
    assert.equal(await resource.getByRole('definition').count(), 4);
    const deviceList = catalog.getByRole('region', { name: 'Devices' });
    await deviceList.locator('a[aria-current=page]').waitFor({ timeout: 3000 });
    assert.equal(await catalog.locator('.catalog-compact:visible').getByRole('searchbox').inputValue(), 'depot');
    await resource.click();
    const chart = page.locator('.tracking-view');
    await chart.getByRole('heading', { name: 'Grid-wide resource history' }).waitFor({ timeout: 3000 });
    const tabs = catalog.getByRole('navigation', { name: 'Tracking', exact: true });
    const parent = new URLSearchParams((await tabs.getByText('Devices').getAttribute('href')).split('?')[1]);
    assert.equal(parent.get('search'), 'depot');
    assert.equal(parent.get('sort'), 'EXTRACTS');
    assert.equal(parent.get('after'), deviceId);
    await chart.getByRole('link', { name: /Tracking/ }).click();
    await resource.waitFor();
    await open('← Devices');
    await catalog.locator('.catalog-compact:visible').waitFor({ state: 'hidden', timeout: 3000 });
    await row.waitFor();
    assert.equal(await catalog.getByRole('searchbox').inputValue(), 'depot');
    await open('← Tracking');
    await resource.waitFor();
    assert.equal(await catalog.getByRole('searchbox').inputValue(), 'iron');
    await resource.click();
    await chart.getByRole('combobox', { name: 'Period' }).selectOption('86400000');
    const ranked = chart.getByRole('link', { name: /Ore depot.*NORTH/ });
    await ranked.waitFor({ timeout: 3000 });
    assert.match(await ranked.innerText(), /-12, 62, 8/);
    const other = chart.getByRole('link', { name: /Ore depot.*WEST/ });
    assert.match(await other.innerText(), /42, 62, 8/);
    assert.match(await other.getAttribute('href'), /deviceId=1234/);
    assert.match(await ranked.innerText(), /23,456/);
    for (const width of [1280, 390]) {
        await page.setViewportSize({ width, height: 800 });
        const list = await catalog.locator('.catalog-compact:visible').boundingBox();
        const detail = await catalog.locator('.tracking-detail').boundingBox();
        assert.ok(width === 1280 ? list.x + list.width <= detail.x : list.y + list.height <= detail.y);
        assert.ok(detail.height > 200 && detail.y + detail.height <= 801);
        assert.ok(await catalog.locator('.tracking-detail').evaluate((el) => el.scrollWidth <= el.clientWidth));
    }
    const detailScroll = catalog.locator('.tracking-detail');
    await chart.getByRole('button', { name: 'Known initiators' }).click({ timeout: 3000 });
    assert.ok(await chart.locator('.tracking-breakdown').evaluate((el) => el.contains(document.activeElement)));
    await ranked.scrollIntoViewIfNeeded();
    const chartOffset = await detailScroll.evaluate((el) => el.scrollTop);
    assert.ok(chartOffset > 0);
    await ranked.click();
    await chart.waitFor({ state: 'hidden', timeout: 3000 });
    await resource.waitFor();
    await open('← Tracking');
    await ranked.waitFor({ timeout: 3000 });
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
    await open('← Tracking');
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
    await catalog.getByRole('link', { name: 'Znani inicjatorzy' }).click({ timeout: 3000 });
    await catalog.getByText(/Brak znanych inicjatorów/).waitFor({ timeout: 3000 });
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
    await catalog.getByRole('link', { name: 'First page' }).click({ timeout: 3000 });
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
    const tabs = catalog.getByRole('navigation', { name: 'Tracking', exact: true });
    await tabs.getByText('Devices').click();
    await page.waitForURL(/devices=1/);
    check();
    await tabs.getByText('Resources').click();
    await page.waitForURL((url) => !url.hash.includes('devices=1'));
    check();
    assert.equal(await catalog.getByRole('combobox', { name: 'Sort by' }).inputValue(), 'NAME');
});
