const { test } = require('node:test');
const assert = require('node:assert/strict');
const { fixture, iron } = require('./fixtures.cjs');

const offline = 'DDDDDDDDDDDDDDDDDDDDDA';

test('admin can explore archived resources and crafting with no live network and return to the search', async (t) => {
    const { page, base, options } = await fixture(t);
    options.isAdmin = true;
    const end = Date.now() - 2 * 86400000;
    const archiveReads = [];
    await page.route('**/api/grids', (route) => route.fulfill({ json: { status: 'OK', data: [] } }));
    await page.route('**/api/admin/archive**', (route) => {
        const search = new URL(route.request().url()).searchParams.get('search');
        return route.fulfill({
            json: {
                status: 'OK',
                data: [
                    {
                        key: offline,
                        name: 'Old Base',
                        firstObserved: end - 3600000,
                        lastObserved: end,
                        rowCount: 875,
                        deviceRowCount: 44,
                        craftingCount: 17,
                        retentionDays: 7,
                        craftingRetentionDays: 5,
                        resourceMatch: search === 'iron'
                    }
                ],
                limits: {
                    historyMaxRowsPerGrid: 250000,
                    deviceHistoryMaxRowsPerGrid: 1000000,
                    historyMaxJobsPerGrid: 1000
                },
                nextAfter: null
            }
        });
    });
    await page.route('**/api/grids/' + offline + '/**', (route) => {
        const u = new URL(route.request().url());
        archiveReads.push(u);
        return route.fulfill({
            json: {
                status: 'OK',
                data: u.pathname.endsWith('/tracking/resources')
                    ? [iron]
                    : u.pathname.endsWith('/resource-history')
                      ? { points: [], baseline: null, enabled: false, complete: true, truncated: false }
                      : [],
                windowEnd: end
            }
        });
    });
    await page.setViewportSize({ width: 390, height: 812 });
    await page.goto(base + '#/archive?search=iron');
    const archive = page.locator('.server-archive');
    const network = archive.getByRole('link', { name: /Old Base/ });
    await network.waitFor({ timeout: 4000 });
    assert.ok(await archive.evaluate((el) => el.scrollWidth <= el.clientWidth));
    const total = archive.getByRole('link', { name: 'Resource history' });
    assert.doesNotMatch(await total.getAttribute('href', { timeout: 2000 }), /search=/);
    await network.click();
    await page
        .getByRole('link', { name: /Iron Ingot/ })
        .first()
        .click({ timeout: 4000 });
    await page.locator('.tracking-view').waitFor({ timeout: 4000 });
    assert.ok(await page.locator('.archive-context').evaluate((el) => el.scrollWidth <= el.clientWidth));
    await page
        .locator('.tracking-view')
        .getByText(/No history has been recorded/)
        .first()
        .waitFor({ timeout: 3000 });
    assert.doesNotMatch(await page.locator('.tracking-view').innerText(), /tracking is off/i);
    const chart = page.locator('.tracking-view');
    await chart.getByRole('combobox', { name: 'Period' }).selectOption('86400000');
    await page.locator('.tracking-controls time[datetime="' + new Date(end).toISOString() + '"]').waitFor();
    assert.equal(await page.getByRole('link', { name: 'Return to live' }).count(), 0);
    await Promise.all([
        page.waitForResponse((r) => r.url().includes('/crafting-history?'), { timeout: 4000 }),
        page
            .locator('.archive-context')
            .getByRole('link', { name: /Crafting history/ })
            .click({ timeout: 4000 })
    ]);
    await page
        .locator('.archive-context')
        .getByRole('link', { name: /All networks/ })
        .click({ timeout: 4000 });
    assert.equal(await archive.getByRole('searchbox').inputValue(), 'iron');
    assert(archiveReads.length > 0);
    for (const u of archiveReads) assert.equal(u.searchParams.get('archive'), 'true', u.href);
    for (const suffix of ['/tracking/resources', '/resource-history', '/tracking/devices', '/crafting-history'])
        assert(
            archiveReads.some((u) => u.pathname.endsWith(suffix)),
            suffix
        );
    for (const u of archiveReads.filter((u) => !u.pathname.endsWith('/crafting-history')))
        assert.equal(u.searchParams.get('until'), String(end), u.href);
    const resources = archiveReads.find((u) => u.pathname.endsWith('/tracking/resources'));
    assert.equal(resources.searchParams.get('search'), 'iron');
    assert.equal(resources.searchParams.get('until'), String(end));
});
test('archive refresh still reloads stored data when live network discovery fails', async (t) => {
    const { page, base, options } = await fixture(t);
    options.isAdmin = true;
    await page.route('**/api/grids', (route) =>
        route.fulfill({ status: 503, json: { status: 'SERVER_BUSY', data: null } })
    );
    let count = 0;
    await page.route('**/tracking/resources?**', (route) =>
        route.fulfill({ json: { status: 'OK', data: [{ ...iron, displayName: 'Sample ' + ++count }] } })
    );
    await page.goto(base + '#/archive/' + offline + '/tracking');
    const list = page.locator('.tracking-catalog');
    await list.getByText('Sample 1').first().waitFor({ timeout: 4000 });
    await page.locator('#refresh[aria-busy=false]').click({ timeout: 4000 });
    await list.getByText('Sample 2').first().waitFor({ timeout: 3000 });
});

test('a player cannot open the admin archive by typing an archive URL', async (t) => {
    const { page, base } = await fixture(t);
    const reads = [];
    page.on('request', (req) => {
        if (req.url().includes('/admin/archive') || req.url().includes('archive=true')) reads.push(req.url());
    });
    await page.goto(base + '#/archive/' + offline + '/tracking');
    await page.locator('#missing').waitFor({ timeout: 4000 });
    assert.equal(await page.getByRole('link', { name: 'Server archive' }).count(), 0);
    assert.deepEqual(reads, []);
});
