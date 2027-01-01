const { test } = require('node:test');
const assert = require('node:assert/strict');
const { fixture, gridA } = require('./fixtures.cjs');

test('archive distinguishes recent jobs from saved measurement windows and links only live networks', async (t) => {
    const { page, base, options } = await fixture(t);
    options.isAdmin = true;
    const day = 86400000;
    const lastObserved = Date.UTC(2026, 11, 20);
    const lastCrafted = lastObserved + day;
    const network = {
        key: gridA,
        name: 'Factory',
        firstObserved: lastObserved - day,
        lastObserved,
        lastCrafted,
        rowCount: 20,
        deviceRowCount: 4,
        craftingCount: 3,
        retentionDays: 7,
        craftingRetentionDays: 2,
        resourceMatch: true
    };
    await page.route('**/api/admin/archive**', (route) =>
        route.fulfill({
            json: {
                status: 'OK',
                data: [
                    network,
                    { ...network, key: 'DDDDDDDDDDDDDDDDDDDDDA', name: 'Offline', lastCrafted: null, craftingCount: 0 }
                ],
                limits: { historyMaxRowsPerGrid: 100, deviceHistoryMaxRowsPerGrid: 200, historyMaxJobsPerGrid: 10 }
            }
        })
    );
    await page.goto(base + '#/archive?search=iron');
    const archive = page.locator('.server-archive');
    const row = archive.getByRole('listitem').first();
    const historic = row.getByRole('link', { name: 'Factory' });
    await historic.waitFor({ timeout: 4000 });
    const target = await historic.getAttribute('href');
    assert.match(target, /archive\/.+\/tracking/);
    assert.match(target, /search=iron/);
    assert.match(target, new RegExp('until=' + lastObserved));
    const live = archive.getByRole('link', { name: 'Open live network' });
    await live.first().waitFor({ timeout: 3000 });
    assert.equal(await live.count(), 1);
    assert.equal(await live.getAttribute('href'), '#/grids/' + gridA + '/items');
    const times = await row.locator('time').evaluateAll((nodes) => nodes.map((node) => Date.parse(node.dateTime)));
    assert.equal(times[0], lastCrafted);
    assert.ok(times.includes(lastObserved + 7 * day));
    assert.ok(times.includes(lastCrafted + 2 * day));
    assert.match(await row.innerText(), /20 of 100 rows/);
    assert.match(await row.innerText(), /3 of 10 jobs/);
    await row.locator('summary').click();
    assert.equal(await row.locator('code').innerText(), gridA);
    const copied = [];
    await page.exposeFunction('captureKey', (key) => copied.push(key));
    await page.evaluate(() => {
        navigator.clipboard.writeText = window.captureKey;
    });
    await row.getByRole('button', { name: 'Copy key' }).click();
    await row.getByText('Copied').waitFor({ timeout: 2000 });
    assert.deepEqual(copied, [gridA]);
    await row.locator('summary').click();
    await page.evaluate(() => {
        navigator.clipboard.writeText = async () => {
            throw new Error('Clipboard disabled');
        };
    });
    await row.getByRole('button', { name: 'Copy key' }).click();
    await row.getByText('Select the full key to copy it.').waitFor();
    assert.ok(await row.locator('code').isVisible());
});
