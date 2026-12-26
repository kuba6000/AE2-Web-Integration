const test = require('node:test');
const assert = require('node:assert/strict');
const path = require('node:path');
const { pathToFileURL } = require('node:url');

const modules = Promise.all(
    ['requesters', 'i18n'].map(
        (name) =>
            import(pathToFileURL(path.resolve(__dirname, `../../build/generated/frontend/assets/web/app/${name}.js`)))
    )
);

test('standing orders have a localized prefix and a literal order name', async () => {
    const [{ requesterLabel }, { createI18n }] = await modules;
    const i18n = createI18n();
    const order = { source: 'STANDING_ORDER', player: null, orderKey: 'key', orderName: '<b>Plastic</b>' };
    assert.equal(requesterLabel(order, i18n.forLanguage('en').common), 'Standing order: <b>Plastic</b>');
    assert.equal(requesterLabel(order, i18n.forLanguage('pl').common), 'Zlecenie stałe: <b>Plastic</b>');
});

test('players keep their own names, including look-alikes of the reserved sources', async () => {
    const [{ requesterLabel }, { createI18n }] = await modules;
    const i18n = createI18n();
    const { common } = i18n.forLanguage('en');
    const polish = i18n.forLanguage('pl').common;
    const player = { source: 'PLAYER', player: { uuid: 'u', name: 'Automation' } };
    assert.equal(requesterLabel(player, polish), 'Automation');
    assert.notEqual(requesterLabel(player, polish), requesterLabel({ source: 'AUTOMATION', player: null }, polish));
    assert.equal(requesterLabel({ source: 'WEB', player: null }, common), 'Web');
});
