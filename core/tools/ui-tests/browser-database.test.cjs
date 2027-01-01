const { test } = require('node:test');
const assert = require('node:assert/strict');
const { fixture, clickTab, gridA } = require('./fixtures.cjs');

test('Administration opens saved data on demand and keeps table counts when dbstat is absent', async (t) => {
    const { page, base, options } = await fixture(t, '/ae2', {}, { autoRefresh: true });
    options.isAdmin = true;
    const path = 'world/ae2webintegration/grids.sqlite';
    let reads = 0;
    await page.route('**/api/admin/database', (route) => {
        reads++;
        const sizes = reads === 1;
        return route.fulfill({
            json: {
                status: 'OK',
                data: {
                    path,
                    sqliteVersion: '3.53.4',
                    schemaVersion: 12,
                    databaseBytes: 65536,
                    freeBytes: 4096,
                    walBytes: 0,
                    tables: [
                        { name: 'grids', rows: 12, dataBytes: sizes ? 4096 : null, indexBytes: sizes ? 0 : null },
                        {
                            name: 'history_flow_devices',
                            rows: 2,
                            dataBytes: sizes ? 16384 : null,
                            indexBytes: sizes ? 8192 : null
                        }
                    ]
                }
            }
        });
    });
    await page.route('**/api/admin/archive**', (route) => route.fulfill({ json: { status: 'OK', data: [] } }));
    await page.goto(base + '#/grids/' + gridA + '/items');
    const nav = page.getByRole('navigation');
    const admin = nav.getByRole('link', { name: 'Administration' });
    await admin.click({ timeout: 4000 });
    await nav.getByRole('link', { name: 'Server archive' }).waitFor({ timeout: 3000 });
    assert.equal(reads, 0);
    await nav.getByRole('link', { name: 'Database' }).click();
    const region = page.getByRole('region', { name: 'Database' });
    await region.getByText(path).waitFor({ timeout: 4000 });
    const rows = region.getByRole('row');
    assert.match(await rows.nth(1).innerText(), /history_flow_devices/);
    assert.match(await rows.nth(2).innerText(), /0 B/);
    await region.getByRole('button', { name: 'Rows', exact: true }).click();
    assert.match(await rows.nth(1).innerText(), /grids/);
    await page.clock.fastForward(15000);
    assert.equal(reads, 1);
    await page.locator('#refresh').click();
    await region.getByText('Not available', { exact: true }).first().waitFor({ timeout: 3000 });
    assert.match(await rows.nth(1).innerText(), /grids\s+12/);
    assert.equal(reads, 2);
    await region.getByRole('link', { name: 'Server archive' }).click();
    await page.locator('.server-archive').waitFor();
    await nav.getByRole('link', { name: 'Settings', exact: true }).click();
    await nav.getByRole('link', { name: 'About' }).click();
    await page.getByRole('region', { name: 'About', exact: true }).waitFor({ timeout: 3000 });
    assert.equal(await nav.getByRole('link', { name: 'Database' }).count(), 0);
    await page.setViewportSize({ width: 375, height: 740 });
    await clickTab(page, 'Database');
    await region.getByText(path).waitFor({ timeout: 4000 });
    assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
});

test('Database is not available to a player, even by direct URL', async (t) => {
    const { page, base, options } = await fixture(t);
    await page.goto(base + '#/database');
    await page.locator('#missing').waitFor({ timeout: 4000 });
    assert.equal(await page.getByRole('link', { name: 'Administration' }).count(), 0);
    assert.ok(!options.requests.some((request) => request.path.startsWith('/api/admin/database')));
});
