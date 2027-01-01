const { test } = require('node:test');
const assert = require('node:assert/strict');
const { gridA, gridB, iron, fixture, refreshingFixture, poll, atlasFixture } = require('./fixtures.cjs');

const sample = {
    nodeCount: 73,
    truncated: false,
    channelsEnabled: true,
    infiniteEnergy: false,
    storedEnergy: 345.5,
    maxEnergy: 500,
    averageInput: 0,
    averageUsage: 1.25,
    channelsUsed: 3,
    machines: [{ resource: { ...iron, displayName: 'ME Drive' }, count: 4, idlePower: 2.5, missingChannel: true }]
};

test('network status reads only on entry, grid change and explicit refresh, preserving drafts', async (t) => {
    const { page, options, base } = await refreshingFixture(t);
    const reads = () => options.requests.filter((r) => r.path.endsWith('/network-status')).map((r) => r.path);
    options.networkStatus = sample;
    await page.goto(`${base}#/grids/${gridA}/items`);
    await page.locator('#settings-link').waitFor();
    assert.deepEqual(reads(), []);
    await page.locator('#settings-link').click();
    const panel = page.locator('.network-status');
    await panel.getByText('ME Drive').waitFor();
    assert.ok(await panel.getByRole('region', { name: 'Network machines' }).isVisible());
    for (const text of ['73', '345.5 AE', '500 AE', '0 AE/t', '1.25 AE/t', '2.5 AE/t', 'Missing channel']) {
        assert.ok((await panel.innerText()).includes(text), text);
    }
    await page.locator('#network-name').fill('Draft');
    const discovery = page.waitForResponse((r) => r.url().endsWith('/api/grids'));
    await page.clock.fastForward(10000);
    await discovery;
    await page.locator('#refresh[aria-busy="false"]').waitFor();
    const first = `/api/grids/${gridA}/network-status`;
    assert.deepEqual(reads(), [first]);
    options.networkStatus = { ...sample, channelsEnabled: false, channelsUsed: null, machines: [] };
    const pending = Promise.withResolvers();
    await page.route('**/api/grids', (route) => pending.resolve(route), { times: 1 });
    await page.clock.fastForward(10000);
    const poll = await pending.promise;
    await page.locator('#refresh').click();
    await poll.continue();
    await panel.getByText('Disabled').waitFor();
    await page.locator('#refresh[aria-busy="false"]').waitFor();
    assert.deepEqual(reads(), [first, first]);
    assert.equal(await page.locator('#network-name').inputValue(), 'Draft');
    await page.goto(`${base}#/grids/${gridB}/settings`);
    await panel.getByText('Disabled').waitFor();
    assert.deepEqual(reads(), [first, first, `/api/grids/${gridB}/network-status`]);
});

test('changing networks cancels an outstanding status read and displays partial measurements on a Polish phone', async (t) => {
    const { page, options, base } = await fixture(t, '', { locale: 'pl-PL', viewport: { width: 360, height: 740 } });
    options.networkStatus = {
        ...sample,
        truncated: true,
        channelsUsed: null,
        averageInput: null,
        machines: [{ ...sample.machines[0], missingChannel: null, idlePower: null }]
    };
    const old = `/api/grids/${gridA}/network-status`;
    const started = page.waitForRequest((r) => r.url().includes(old));
    const cancelled = page.waitForEvent('requestfailed', { predicate: (r) => r.url().includes(old) });
    await page.route(`**${old}*`, () => {});
    await page.goto(`${base}#/grids/${gridA}/settings`);
    await started;
    await page.goto(`${base}#/grids/${gridB}/settings`);
    await cancelled;
    const panel = page.locator('.network-status');
    await panel.getByText('ME Drive').waitFor();
    assert.match(await panel.innerText(), /Częściowe/);
    assert.match(await panel.innerText(), /Brak danych/);
    assert.equal(
        await panel.evaluate(
            (el) => el.scrollWidth <= el.clientWidth && document.documentElement.scrollWidth <= window.innerWidth
        ),
        true
    );
    const snapshot = await panel.innerText();
    const refresh = Promise.withResolvers();
    await page.route('**/network-status*', (route) => refresh.resolve(route), { times: 1 });
    await page.locator('#refresh').click();
    const waiting = await refresh.promise;
    assert.equal(await panel.innerText(), snapshot);
    await waiting.fulfill({ status: 503, json: { status: 'SERVER_BUSY', data: null } });
    await panel.getByText(/Serwer jest zajęty/).waitFor();
    await page.locator('#network-name').fill('Still editable');
    assert.equal(await panel.getByText('ME Drive').count(), 0);
});

test('network status invites a manual refresh after grid discovery recovers without scanning on a poll', async (t) => {
    const { page, options, base } = await refreshingFixture(t);
    options.networkStatus = sample;
    await page.goto(`${base}#/grids/${gridA}/settings`);
    const panel = page.locator('.network-status');
    await panel.getByText('ME Drive').waitFor();
    options.grids = [];
    await poll(page);
    await page
        .locator('.settings-view')
        .getByText(/network is not available/i)
        .waitFor();
    assert.equal(await panel.isVisible(), false);
    delete options.grids;
    await poll(page);
    await page.locator('#network-name').waitFor();
    assert.ok(await panel.getByText(/refresh to load network status/i).isVisible());
    assert.equal(options.requests.filter((r) => r.path.endsWith('/network-status')).length, 1);
    await page.locator('#refresh').click();
    await panel.getByText('ME Drive').waitFor();
    assert.equal(options.requests.filter((r) => r.path.endsWith('/network-status')).length, 2);
});

test('network status drops obsolete machine icons on atlas replacement without scanning again', async (t) => {
    const { page, options, base } = await refreshingFixture(t);
    await atlasFixture(page, options);
    const machine = sample.machines[0];
    options.networkStatus = {
        ...sample,
        machines: [{ ...machine, resource: { ...machine.resource, icon: { page: 0, x: 0, y: 0 } } }]
    };
    await page.goto(`${base}#/web-settings`);
    await page.getByRole('combobox', { name: 'Terminal display', exact: true }).selectOption('both');
    await page.goto(`${base}#/grids/${gridA}/settings`);
    const icon = page.locator('.network-machines .resource-icon-ready');
    await icon.waitFor();
    options.pack.packId = 'c'.repeat(64);
    await poll(page);
    await icon.waitFor({ state: 'detached' });
    assert.ok(await page.locator('.network-machines').getByText('ME Drive').isVisible());
    assert.equal(options.requests.filter((r) => r.path.endsWith('/network-status')).length, 1);
});

test('network status separates infinite energy from unknown values and prioritizes missing channels', async (t) => {
    const { page, options, base } = await fixture(t);
    const machine = sample.machines[0];
    options.networkStatus = {
        ...sample,
        infiniteEnergy: true,
        storedEnergy: null,
        maxEnergy: null,
        machines: [{ ...machine, count: 15, missingChannel: false, idlePower: 0.00025 }, machine]
    };
    await page.goto(`${base}#/grids/${gridA}/settings`);
    const panel = page.locator('.network-status');
    await panel.getByText('Missing channel').waitFor();
    assert.equal(await panel.getByText('Infinite', { exact: true }).count(), 2);
    const rows = panel.locator('tbody tr');
    assert.match(await rows.first().innerText(), /Missing channel/);
    assert.match(await rows.last().innerText(), /0\.00025 AE\/t/);
    options.settingsError = 'NO_PERMISSIONS';
    await page.locator('#refresh').click();
    await page
        .locator('.settings-view')
        .getByText(/no longer have access/i)
        .waitFor();
    assert.equal(await panel.isVisible(), false);
});
