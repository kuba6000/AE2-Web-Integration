const test = require('node:test');
const assert = require('node:assert/strict');
const path = require('node:path');
const { pathToFileURL } = require('node:url');

const moduleUrl = pathToFileURL(path.resolve(__dirname, '../../build/generated/frontend/assets/web/app/terminal.js'));
const order = (orderKey, enabled = true) => ({
    orderKey,
    invalid: null,
    status: null,
    definition: {
        name: orderKey,
        enabled,
        cooldownSeconds: 0,
        trigger: { type: 'stockAtLeast', resource: 'iron', amount: 5, count: null, children: null, child: null },
        action: {
            resource: 'iron',
            amount: { type: 'fillTo', batch: null, target: 10, maxBatch: 10 },
            options: { lightMode: false, ignoreMissing: false },
            cpu: { type: 'any', key: null }
        }
    }
});
const listing = (orders) => ({
    data: { serverEnabled: true, gridEnabled: true, maxOrders: 10, orders, resources: {} },
    icons: null
});

async function app(t, overrides = {}, preferences = { autoRefresh: false }) {
    const before = global.document;
    global.document = new EventTarget();
    const { createTerminal } = await import(moduleUrl);
    const terminal = createTerminal(
        {
            grids: async () => [{ key: 'a' }],
            iconPack: async () => ({ available: false, packId: null }),
            resourcePins: async () => ({ data: [], icons: null }),
            settings: async () => ({ stockSampleIntervalSeconds: 300 }),
            cpus: async () => ({ data: {}, icons: null }),
            items: async () => ({ data: [], icons: null }),
            standingOrders: async () => listing([order('o1')]),
            ...overrides
        },
        {
            values: preferences,
            set(name, value) {
                this.values[name] = value;
            }
        },
        { enabled() {}, dispose() {} },
        {}
    );
    t.after(() => {
        terminal.dispose();
        global.document = before;
    });
    return terminal;
}
const listRoute = { view: 'standing-orders', gridKey: 'a', editor: null };
const editorRoute = { view: 'standing-orders', gridKey: 'a', editor: { order: null, itemKey: null } };

test('the transport reports standing order conflicts and unavailable storage', async (t) => {
    const { createApi } = await import(new URL('api.js', moduleUrl));
    const api = createApi(new URL('https://example.test/'), () => assert.fail());
    t.mock.method(global, 'fetch', async (_url, init) =>
        init.method === 'PATCH'
            ? Response.json({ status: 'STANDING_ORDER_CHANGED', data: null }, { status: 409 })
            : Response.json({ status: 'STANDING_ORDERS_UNAVAILABLE', data: null }, { status: 503 })
    );
    await assert.rejects(api.standingOrders('a'), { status: 'STANDING_ORDERS_UNAVAILABLE' });
    await assert.rejects(api.updateStandingOrder('a', 'o1', { name: 'Mine', expected: { name: 'Old' } }), {
        status: 'STANDING_ORDER_CHANGED'
    });
});

test('disabling an order immediately hides stale crafting details with automatic refresh off', async (t) => {
    const crafting = { status: 'CRAFTING', activeCpuKey: 'cpu', craftingSince: 100, lastSubmittedAmount: 5 };
    const terminal = await app(t, {
        standingOrders: async () => listing([{ ...order('o1'), status: crafting }]),
        updateStandingOrder: async (_grid, key, patch) => listing([{ ...order(key, patch.enabled), status: crafting }])
    });
    terminal.route(listRoute);
    await terminal.refresh();
    const state = terminal.state.standingOrders;
    assert.equal(state.orders[0].status.activeCpuKey, 'cpu');
    await terminal.standingOrders.setEnabled('o1', false);
    const runtime = state.orders[0].status;
    assert.equal(runtime.status, 'DISABLED');
    assert.equal(runtime.activeCpuKey, null);
    assert.equal(runtime.craftingSince, 0);
});

test('a save conflict refreshes the listing and retains the draft until the user reopens the order', async (t) => {
    let current = order('o1');
    const terminal = await app(t, {
        standingOrders: async () => listing([current]),
        updateStandingOrder: async () => {
            current = order('o1');
            current.definition.name = 'Theirs';
            throw Object.assign(new Error(), { status: 'STANDING_ORDER_CHANGED' });
        }
    });
    const route = { ...listRoute, editor: { order: 'o1', itemKey: null } };
    terminal.route(route);
    await terminal.refresh();
    terminal.standingOrders.edit({ type: 'name', value: 'Mine' });
    await terminal.standingOrders.save();
    await new Promise((resolve) => setImmediate(resolve));
    const state = terminal.state.standingOrders;
    assert.equal(state.orders[0].definition.name, 'Theirs');
    assert.equal(state.editor.formError, 'STANDING_ORDER_CHANGED');
    assert.equal(state.editor.draft.name, 'Mine');
    assert.equal(state.editor.saving, false);
    terminal.route(listRoute);
    terminal.route(route);
    await terminal.refresh();
    assert.equal(state.editor.draft.name, 'Theirs');
});

test('manual refresh updates the editor CPU choices without resetting its draft', async (t) => {
    let cpus = { old: { name: 'Old CPU', acceptsPlayerJobs: true } };
    const terminal = await app(t, { cpus: async () => ({ data: cpus, icons: null }) });
    terminal.route(editorRoute);
    await terminal.refresh();
    terminal.standingOrders.edit({ type: 'name', value: 'Unsaved order' });
    assert.deepEqual(
        terminal.state.standingOrders.cpus.map((cpu) => cpu.key),
        ['old']
    );
    cpus = { replacement: { name: 'Replacement CPU', acceptsPlayerJobs: true } };
    await terminal.refresh();
    assert.deepEqual(
        terminal.state.standingOrders.cpus.map((cpu) => cpu.key),
        ['replacement']
    );
    assert.equal(terminal.state.standingOrders.editor.draft.name, 'Unsaved order');
});

test('a change in flight still delivers its answer when the icon setting changes meanwhile', async (t) => {
    let release;
    const terminal = await app(t, {
        updateStandingOrder: () =>
            new Promise((resolve) => {
                release = () => resolve(listing([order('o1', false)]));
            })
    });
    terminal.route(listRoute);
    await terminal.refresh();
    const orders = terminal.state.standingOrders;
    assert.equal(orders.status, 'ready');
    const change = terminal.standingOrders.setEnabled('o1', false);
    assert.equal(orders.pending, true);
    terminal.displayIcons(true);
    release();
    await change;
    assert.equal(orders.pending, false, 'the controls are usable again');
    assert.equal(orders.orders[0].definition.enabled, false, 'the answer replaced the list');
});

test('a refusal that says the list is outdated reads the list again', async (t) => {
    let reads = 0;
    const terminal = await app(t, {
        standingOrders: async () => {
            reads++;
            return listing(reads === 1 ? [order('o1')] : []);
        },
        runStandingOrder: async () => {
            throw Object.assign(new Error('gone'), { status: 'STANDING_ORDER_NOT_FOUND' });
        }
    });
    terminal.route(listRoute);
    await terminal.refresh();
    await terminal.standingOrders.run('o1');
    await new Promise((resolve) => setImmediate(resolve));
    assert.equal(reads, 2);
    assert.deepEqual(terminal.state.standingOrders.orders, []);
});

test('an editor whose order disappears becomes a missing one instead of repeating its refusal', async (t) => {
    let present = true;
    const terminal = await app(t, {
        standingOrders: async () => listing(present ? [order('o1')] : []),
        updateStandingOrder: async () => {
            throw Object.assign(new Error('gone'), { status: 'STANDING_ORDER_NOT_FOUND' });
        }
    });
    terminal.route({ view: 'standing-orders', gridKey: 'a', editor: { order: 'o1', itemKey: null } });
    await terminal.refresh();
    assert.equal(terminal.state.standingOrders.editor.status, 'ready');
    present = false;
    terminal.standingOrders.edit({ type: 'name', value: 'Renamed' });
    await terminal.standingOrders.save();
    await new Promise((resolve) => setImmediate(resolve));
    const editor = terminal.state.standingOrders.editor;
    assert.equal(editor.status, 'missing');
    assert.equal(editor.saving, false);
});

function liveItems() {
    const open = [];
    return {
        open,
        active: () => open.filter((stream) => !stream.closed).length,
        api: {
            items: async (_grid, _signal, _icons, live) => ({
                data: [],
                icons: null,
                ...(live ? { view: { generation: '1', revision: '1' }, subscription: `s${open.length}` } : {})
            }),
            itemEvents() {
                const stream = { closed: false };
                open.push(stream);
                return () => {
                    stream.closed = true;
                };
            }
        }
    };
}

test('an open editor keeps one inventory snapshot across status polls and preference changes', async (t) => {
    const streams = liveItems();
    const reads = [];
    const terminal = await app(
        t,
        {
            ...streams.api,
            items: async (...args) => {
                reads.push(args[3]);
                return streams.api.items(...args);
            }
        },
        { autoRefresh: true }
    );
    terminal.route(editorRoute);
    await terminal.refresh();
    await terminal.refresh({ automatic: true });
    terminal.preference('autoRefresh', false);
    terminal.preference('autoRefresh', true);
    await terminal.refresh({ automatic: true });
    assert.deepEqual(reads, [false], 'the editor requests the plain inventory once');
    assert.equal(streams.open.length, 0);
    terminal.route(listRoute);
    terminal.route(editorRoute);
    assert.equal(reads.length, 2, 'reopening the editor obtains a fresh inventory');
});

test('a manual terminal loads one full list even if icon discovery finishes late', async (t) => {
    t.mock.timers.enable({ apis: ['setTimeout'] });
    const reads = [];
    let publish;
    const pack = new Promise((resolve) => {
        publish = resolve;
    });
    const terminal = await app(t, {
        iconPack: () => pack,
        items: async (_grid, _signal, icons, live) => {
            reads.push({ icons, live });
            return { data: [], icons: null };
        }
    });
    terminal.displayIcons(true);
    terminal.route({ view: 'items', gridKey: 'a' });
    await terminal.refresh();
    publish({ available: true, packId: 'pack' });
    await new Promise((resolve) => setImmediate(resolve));
    t.mock.timers.tick(15000);
    await new Promise((resolve) => setImmediate(resolve));
    assert.deepEqual(reads, [{ icons: true, live: false }]);
    await terminal.refresh();
    assert.equal(reads.length, 2, 'manual refresh requests another snapshot');
});

test('disabling automatic updates closes the terminal stream even before its ready event', async (t) => {
    t.mock.timers.enable({ apis: ['setTimeout'] });
    const items = liveItems();
    const reads = t.mock.method(items.api, 'items');
    const terminal = await app(t, items.api, { autoRefresh: true });
    terminal.route({ view: 'items', gridKey: 'a' });
    await terminal.refresh();
    assert.equal(items.active(), 1);
    terminal.preference('autoRefresh', false);
    assert.equal(items.active(), 0);
    t.mock.timers.tick(6000);
    await new Promise((resolve) => setImmediate(resolve));
    assert.equal(reads.mock.callCount(), 1, 'a pending refresh must not start a manual inventory read');
});

function fillNewOrder(terminal) {
    const edit = terminal.standingOrders.edit;
    edit({ type: 'name', value: 'Keep iron' });
    edit({ type: 'conditionValue', index: 0, value: '5' });
    edit({ type: 'amount', field: 'target', value: '10' });
}
const newIronRoute = { view: 'standing-orders', gridKey: 'a', editor: { order: null, itemKey: 'iron' } };

test('an editor for an order missing from the cached list waits for a fresh read before calling it missing', async (t) => {
    let orders = [order('o1')];
    const terminal = await app(t, { standingOrders: async () => listing(orders) });
    terminal.route(listRoute);
    await terminal.refresh();
    orders = [order('o1'), order('o2')];
    terminal.route({ view: 'standing-orders', gridKey: 'a', editor: { order: 'o2', itemKey: null } });
    assert.equal(terminal.state.standingOrders.editor.status, 'loading', 'not missing before the server answered');
    await terminal.refresh();
    assert.equal(terminal.state.standingOrders.editor.status, 'ready');

    terminal.route({ view: 'standing-orders', gridKey: 'a', editor: { order: 'gone', itemKey: null } });
    await terminal.refresh();
    assert.equal(terminal.state.standingOrders.editor.status, 'missing');
});

test('an unconfirmed create keeps the draft and warns even when the list is unchanged', async (t) => {
    let reads = 0;
    const terminal = await app(t, {
        standingOrders: async () => {
            reads++;
            return listing([order('o1')]);
        },
        createStandingOrder: async () => {
            throw Object.assign(new Error('lost'), { status: 'NETWORK_ERROR' });
        }
    });
    terminal.route(newIronRoute);
    await terminal.refresh();
    fillNewOrder(terminal);
    await terminal.standingOrders.save();
    assert.equal(reads, 2);
    const editor = terminal.state.standingOrders.editor;
    assert.equal(editor.draft.name, 'Keep iron');
    assert.equal(editor.formError, 'standingOrderCreateUnconfirmed');
});

test('leaving the editor while a create is in flight still reads the status once the change is answered', async (t) => {
    t.mock.timers.enable({ apis: ['setTimeout'] });
    let release;
    let reads = 0;
    const terminal = await app(t, {
        standingOrders: async () => {
            reads++;
            return listing([order('o1')]);
        },
        createStandingOrder: () =>
            new Promise((resolve) => {
                release = () => resolve(listing([order('o1'), order('o2')]));
            })
    });
    terminal.route(newIronRoute);
    await terminal.refresh();
    fillNewOrder(terminal);
    const saving = terminal.standingOrders.save();
    terminal.route(listRoute);
    await terminal.refresh();
    const before = reads;
    release();
    await saving;
    assert.equal(reads, before, 'nothing is read before the engine had its tick');
    t.mock.timers.tick(2000);
    await new Promise((resolve) => setImmediate(resolve));
    assert.equal(reads, before + 1, 'one settle read after the change was answered');
});

test('with the server switch off a new order is not sent, while an existing one can still be saved', async (t) => {
    const sent = [];
    const before = global.location;
    global.location = { hash: '' };
    t.after(() => {
        global.location = before;
    });
    const off = (orders) => ({ ...listing(orders), data: { ...listing(orders).data, serverEnabled: false } });
    const terminal = await app(t, {
        standingOrders: async () => off([order('o1')]),
        createStandingOrder: async () => {
            sent.push('create');
            return off([order('o1')]);
        },
        updateStandingOrder: async (_grid, _order, body) => {
            sent.push(body);
            return off([order('o1', false)]);
        }
    });
    terminal.route(newIronRoute);
    await terminal.refresh();
    fillNewOrder(terminal);
    await terminal.standingOrders.save();
    assert.deepEqual(sent, []);

    terminal.route({ view: 'standing-orders', gridKey: 'a', editor: { order: 'o1', itemKey: null } });
    await terminal.refresh();
    terminal.standingOrders.edit({ type: 'enabled', value: false });
    await terminal.standingOrders.save();
    assert.deepEqual(sent, [{ enabled: false, expected: { enabled: true } }]);
});

test('the editor reports unsaved changes only while the draft differs from what it opened with', async (t) => {
    const terminal = await app(t);
    terminal.route({ view: 'standing-orders', gridKey: 'a', editor: { order: 'o1', itemKey: null } });
    await terminal.refresh();
    const editor = () => terminal.state.standingOrders.editor;
    assert.equal(editor().dirty, false);
    terminal.standingOrders.edit({ type: 'name', value: 'Renamed' });
    assert.equal(editor().dirty, true);
    terminal.standingOrders.edit({ type: 'name', value: 'o1' });
    assert.equal(editor().dirty, false);
});

test('repairing an unreadable order with the server switch off sends a switched-off order', async (t) => {
    const sent = [];
    const before = global.location;
    global.location = { hash: '' };
    t.after(() => {
        global.location = before;
    });
    const broken = { orderKey: 'b', definition: null, invalid: { reason: 'MALFORMED_JSON', path: '' }, status: null };
    const off = () => ({ ...listing([broken]), data: { ...listing([broken]).data, serverEnabled: false } });
    const terminal = await app(t, {
        standingOrders: async () => off(),
        updateStandingOrder: async (_grid, _order, body) => {
            sent.push(body);
            return off();
        }
    });
    terminal.route({ view: 'standing-orders', gridKey: 'a', editor: { order: 'b', itemKey: null } });
    await terminal.refresh();
    const edit = terminal.standingOrders.edit;
    edit({ type: 'target', resource: { itemKey: 'iron' } });
    fillNewOrder(terminal);
    await terminal.standingOrders.save();
    assert.equal(sent.length, 1);
    assert.equal(sent[0].enabled, false);
    assert.equal(sent[0].expectedInvalid, true);
});

test('opening an order uses the latest saved rules as the baseline for a CPU edit', async (t) => {
    let target = 100;
    let saved;
    const read = () => {
        const current = order('o1');
        current.definition.action.amount.target = target;
        return listing([current]);
    };
    const terminal = await app(t, {
        standingOrders: async () => read(),
        updateStandingOrder: async (_grid, _key, patch) => {
            saved = patch;
            return read();
        }
    });
    const before = global.location;
    global.location = { hash: '' };
    t.after(() => {
        global.location = before;
    });
    terminal.route(listRoute);
    await terminal.refresh();
    terminal.route({ ...listRoute, editor: { order: 'o1', itemKey: null } });
    await terminal.refresh();
    target = 3;
    await terminal.refresh();
    terminal.standingOrders.edit({ type: 'cpu', key: 'cpu' });
    await terminal.standingOrders.save();
    assert.equal(saved.action.amount.target, 3);
    assert.deepEqual(saved.expected, {
        action: {
            resource: 'iron',
            amount: { type: 'fillTo', target: 3, maxBatch: 10 },
            options: { lightMode: false, ignoreMissing: false },
            cpu: { type: 'any' }
        }
    });
});

test('a concurrent rename blocks overwriting the name but allows saving an independent CPU change', async (t) => {
    let current = order('o1');
    const sent = [];
    const terminal = await app(t, {
        standingOrders: async () => listing([current]),
        updateStandingOrder: async (_grid, _key, patch) => {
            sent.push(patch);
            if (patch.expected.name !== undefined && patch.expected.name !== current.definition.name)
                throw Object.assign(new Error(), { status: 'STANDING_ORDER_CHANGED' });
            return listing([current]);
        }
    });
    const before = global.location;
    global.location = { hash: '' };
    t.after(() => {
        global.location = before;
    });
    terminal.route({ ...listRoute, editor: { order: 'o1', itemKey: null } });
    await terminal.refresh();
    terminal.standingOrders.edit({ type: 'name', value: 'Mine' });
    current = order('o1');
    current.definition.name = 'Theirs';
    await terminal.refresh();
    await terminal.standingOrders.save();
    const editor = terminal.state.standingOrders.editor;
    assert.deepEqual(sent, [{ name: 'Mine', expected: { name: 'o1' } }]);
    assert.equal(editor.draft.name, 'Mine');
    assert.equal(editor.formError, 'STANDING_ORDER_CHANGED');
    terminal.standingOrders.edit({ type: 'cpu', key: 'cpu' });
    terminal.standingOrders.edit({ type: 'name', value: 'o1' });
    await terminal.standingOrders.save();
    assert.deepEqual(Object.keys(sent[1]).sort(), ['action', 'expected']);
    assert.deepEqual(Object.keys(sent[1].expected), ['action']);
});

test('confirmed loss of access clears the draft and restoring access opens the current saved order', async (t) => {
    let denied = false;
    const terminal = await app(t, {
        standingOrders: async () => {
            if (denied) throw Object.assign(new Error(), { status: 'NO_PERMISSIONS' });
            return listing([order('o1')]);
        }
    });
    terminal.route({ ...listRoute, editor: { order: 'o1', itemKey: null } });
    await terminal.refresh();
    terminal.standingOrders.edit({ type: 'name', value: 'private draft' });
    denied = true;
    await terminal.refresh();
    assert.notEqual(terminal.state.standingOrders.editor?.draft.name, 'private draft');
    denied = false;
    await terminal.refresh();
    assert.equal(terminal.state.standingOrders.editor?.draft.name, 'o1');
});

test('an unconfirmed create keeps saving locked until the follow-up read finishes', async (t) => {
    let orders = [order('o1')];
    let creates = 0;
    let releaseRead;
    const terminal = await app(t, {
        standingOrders: () => {
            if (creates === 0) return Promise.resolve(listing(orders));
            return new Promise((resolve) => {
                releaseRead = () => resolve(listing(orders));
            });
        },
        createStandingOrder: async () => {
            creates++;
            orders = [order('o1'), order('o2')];
            throw Object.assign(new Error('timeout'), { status: 'TIMEOUT' });
        }
    });
    terminal.route(newIronRoute);
    await terminal.refresh();
    fillNewOrder(terminal);
    const firstSave = terminal.standingOrders.save();
    await new Promise((resolve) => setImmediate(resolve));
    assert.equal(terminal.state.standingOrders.editor.saving, true, 'saving stays locked during follow-up read');
    await terminal.standingOrders.save();
    assert.equal(creates, 1, 'a second save while checking cannot duplicate the order');
    releaseRead();
    await firstSave;
    const state = terminal.state.standingOrders;
    assert.equal(creates, 1, 'a successful follow-up read must not retry the create');
    assert.deepEqual(
        state.orders.map((entry) => entry.orderKey),
        ['o1', 'o2']
    );
    assert.equal(state.editor.saving, false);
    assert.equal(state.editor.formError, 'standingOrderCreateUnconfirmed');
});

test('changing icon preferences during an uncertain create waits for a replacement reconciliation read', async (t) => {
    let creates = 0;
    const pendingReads = [];
    const terminal = await app(t, {
        standingOrders: (_grid, signal) => {
            if (creates === 0) return Promise.resolve(listing([order('existing')]));
            return new Promise((resolve, reject) => {
                pendingReads.push(resolve);
                signal.addEventListener('abort', () =>
                    reject(Object.assign(new Error('aborted'), { name: 'AbortError' }))
                );
            });
        },
        createStandingOrder: async () => {
            creates++;
            throw Object.assign(new Error('reply lost'), { status: 'NETWORK_ERROR' });
        }
    });
    terminal.route(newIronRoute);
    await terminal.refresh();
    fillNewOrder(terminal);
    const saving = terminal.standingOrders.save();
    await new Promise((resolve) => setImmediate(resolve));
    terminal.displayIcons(true);
    await new Promise((resolve) => setImmediate(resolve));
    assert.equal(terminal.state.standingOrders.editor.saving, true, 'an aborted read cannot confirm the create result');
    assert.equal(pendingReads.length, 2, 'the cancelled reconciliation is replaced');
    await terminal.standingOrders.save();
    assert.equal(creates, 1, 'retry stays blocked while the replacement read is pending');
    pendingReads[1](listing([order('existing'), order('created')]));
    await saving;
    assert.equal(terminal.state.standingOrders.editor.saving, false);
    assert.equal(terminal.state.standingOrders.editor.formError, 'standingOrderCreateUnconfirmed');
});
test('a stale refresh aborted by an icon setting change neither overwrites state nor breaks single-flight', async (t) => {
    let calls = 0;
    const resolvers = [];
    const terminal = await app(t, {
        standingOrders: () => {
            calls++;
            if (calls === 1) return Promise.resolve(listing([order('initial')]));
            return new Promise((resolve) => {
                resolvers.push(resolve);
            });
        }
    });
    terminal.route(listRoute);
    await terminal.refresh();
    assert.equal(calls, 1);
    const first = terminal.standingOrders.refresh();
    assert.equal(calls, 2);
    terminal.displayIcons(true);
    assert.equal(calls, 3, 'icon invalidation started a fresh read');
    resolvers[0](listing([order('stale')]));
    await first;
    assert.deepEqual(
        terminal.state.standingOrders.orders.map((entry) => entry.orderKey),
        ['initial'],
        'stale read must not overwrite state'
    );
    const deduped = terminal.standingOrders.refresh();
    assert.equal(calls, 3, 'stale finally must not clear single-flight for the newer read');
    resolvers[1](listing([order('fresh')]));
    await deduped;
    assert.deepEqual(
        terminal.state.standingOrders.orders.map((entry) => entry.orderKey),
        ['fresh']
    );
});

test('blocking the listing cancels any pending settle refresh', async (t) => {
    t.mock.timers.enable({ apis: ['setTimeout'] });
    let reads = 0;
    const terminal = await app(t, {
        standingOrders: async () => {
            reads++;
            if (reads === 1) return listing([order('o1')]);
            throw Object.assign(new Error('forbidden'), { status: 'NO_PERMISSIONS' });
        },
        runStandingOrder: async () => null
    });
    terminal.route(listRoute);
    await terminal.refresh();
    assert.equal(reads, 1);
    await terminal.standingOrders.run('o1');
    await terminal.standingOrders.refresh();
    assert.equal(terminal.state.standingOrders.status, 'error');
    const readsAtError = reads;
    t.mock.timers.tick(2000);
    await new Promise((resolve) => setImmediate(resolve));
    assert.equal(reads, readsAtError, 'cancelled settle timer must not read a blocked grid');
});

test('item picks retain names without installing live icon references in the standing order catalogue', async (t) => {
    const saved = { itemKey: 'iron', displayName: 'Iron', icon: { page: 0, x: 0, y: 0 } };
    const live = { itemKey: 'iron', displayName: 'Iron (live)', icon: { page: 0, x: 64, y: 0 } };
    const orders = listing([order('o1')]);
    orders.data.resources = { iron: saved };
    const terminal = await app(t, { standingOrders: async () => orders });
    terminal.route(editorRoute);
    await terminal.refresh();
    const pick = (item) => terminal.standingOrders.edit({ type: 'target', resource: { itemKey: item.itemKey } }, item);
    const state = terminal.state.standingOrders;
    pick(live);
    assert.deepEqual(state.resources.iron, saved);
    pick({ ...live, itemKey: 'glass', displayName: 'Glass' });
    assert.equal(state.resources.glass.displayName, 'Glass');
    assert.equal(state.resources.glass.icon, null);
    await terminal.refresh();
    assert.deepEqual(state.resources.iron, saved);
    assert.equal(state.resources.glass.icon, null);
});
