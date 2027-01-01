const { test } = require('node:test');
const assert = require('node:assert/strict');
const { fixture, gridA, iron } = require('./fixtures.cjs');

test('resource history separates changes in measured stock from transferred units', async (t) => {
    const { page, base, options } = await fixture(t);
    const until = Date.now() - 1000;
    const from = until - 900000;
    const stock = (observedAt, quantity) => ({
        kind: 'STOCK',
        observedAt,
        generation: '1',
        resource: { ...iron, quantity },
        flowFrom: null
    });
    const flow = {
        kind: 'FLOW',
        generation: '1',
        resource: iron,
        input: '80',
        output: '60',
        inputOperations: '3',
        outputOperations: '2',
        observedAt: until,
        flowFrom: until - 60000
    };
    options.resourceHistory = {
        baseline: stock(from - 1000, '10'),
        points: [stock(from, '100'), stock(until, '150'), flow],
        complete: true,
        truncated: false
    };
    await page.goto(base + '#/grids/' + gridA + '/tracking/iron?until=' + until + '&chartRange=900000');
    const totals = page.locator('.tracking-view .tracking-totals');
    await totals.locator('[data-flow-operations="input"]').waitFor({ timeout: 5000 });
    const values = () =>
        totals.locator('strong').evaluateAll((nodes) => nodes.map((node) => node.getAttribute('aria-label')));
    assert.deepEqual(await values(), ['100', '150', '+50', '80', '60', '+20']);
    options.resourceHistory = { baseline: null, points: [stock(until, '0')], complete: true, truncated: false };
    await page.reload();
    await totals.locator('strong').first().waitFor({ timeout: 5000 });
    assert.deepEqual(await values(), ['—', '0', '—', '—', '—', '—']);
    const observation = { observedAt: until, generation: '1', kind: 'OBSERVATION', resource: null, flowFrom: null };
    options.resourceHistory = {
        baseline: stock(from + 1000, '42'),
        points: [observation],
        complete: false,
        truncated: true
    };
    await page.reload();
    await totals.locator('strong').first().waitFor();
    assert.deepEqual(await values(), ['—', '42', '—', '—', '—', '—']);
    options.resourceHistory = {
        baseline: stock(from - 1000, '42'),
        points: [{ ...observation, observedAt: from + 1000, kind: 'GAP' }, observation],
        complete: false,
        truncated: false
    };
    await page.reload();
    await totals.locator('strong').first().waitFor();
    assert.deepEqual(await values(), ['42', '—', '—', '—', '—', '—']);
});

test('a week of grid totals shows only the final day of device activity on a phone', async (t) => {
    const { page, base, options } = await fixture(t);
    await page.setViewportSize({ width: 390, height: 844 });
    options.settings[gridA].isFlowTracked = true;
    options.settings[gridA].deviceFlowTracked = true;
    const observedAt = Date.now() - 3 * 86400000;
    options.resourceHistory.points = [
        {
            kind: 'FLOW',
            observedAt,
            flowFrom: observedAt - 60000,
            resource: iron,
            generation: '1',
            input: '321',
            output: '0',
            inputOperations: '2',
            outputOperations: '0'
        }
    ];
    const recent = Date.now() - 60000;
    options.resourceHistory.points.push({
        ...options.resourceHistory.points[0],
        observedAt: recent,
        flowFrom: recent - 60000,
        input: '17',
        inputOperations: '1'
    });
    let windowEnd;
    let offset = 0;
    await page.route('**/tracking/devices?**', (route) => {
        windowEnd = Number(new URL(route.request().url()).searchParams.get('until')) - offset;
        return route.fulfill({
            json: {
                status: 'OK',
                data: [],
                windowEnd,
                nextAfter: null,
                unattributed: { input: '17', output: '0', inputOperations: '1', outputOperations: '0' }
            }
        });
    });
    await page.goto(base + '#/grids/' + gridA + '/tracking/iron?chartRange=604800000');
    const chart = page.locator('.tracking-view');
    const plot = chart.locator('.u-over');
    await plot.waitFor();
    assert.equal(await chart.locator('h2').innerText(), iron.displayName);
    const bounds = await plot.boundingBox();
    assert.ok(bounds.y + bounds.height <= page.viewportSize().height, 'The initial viewport includes the plot');
    assert.equal(await chart.getByRole('button', { name: 'Reset zoom' }).count(), 0);
    assert.equal(await chart.locator('.tracking-key').isVisible(), false);
    assert.match(await chart.locator('.tracking-totals').innerText(), /338/);
    // A one-minute transfer spans less than a pixel on a week-long axis.
    const visibleInput = await chart.locator('canvas').evaluate((canvas) => {
        const { data } = canvas.getContext('2d').getImageData(0, 0, canvas.width, canvas.height);
        for (let i = 0; i < data.length; i += 4)
            if (data[i + 1] > Math.max(data[i], data[i + 2]) + 30 && data[i + 3] >= 50) return true;
        return false;
    });
    assert.ok(visibleInput, 'The chart should show the recorded inflow');
    await chart.getByRole('button', { name: 'Devices', exact: true }).click();
    const breakdown = chart.locator('.tracking-breakdown');
    const extra = breakdown.getByRole('listitem').filter({ hasText: 'Unattributed' });
    await extra.waitFor();
    assert.deepEqual(
        await breakdown.locator('time').evaluateAll((nodes) => nodes.map((node) => Date.parse(node.dateTime))),
        [windowEnd - 86400000, windowEnd]
    );
    assert.match(await breakdown.innerText(), /24 h/);
    assert.match(await extra.innerText(), /17/);
    assert.equal(await extra.getByRole('link').count(), 0);

    offset = 60000;
    await page.reload();
    await plot.waitFor();
    await breakdown.locator('time').last().waitFor();
    assert.equal(await extra.count(), 0, 'Device totals with a different end time must stay hidden');
});
