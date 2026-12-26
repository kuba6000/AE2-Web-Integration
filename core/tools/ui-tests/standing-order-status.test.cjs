const test = require('node:test');
const assert = require('node:assert/strict');
const path = require('node:path');
const { pathToFileURL } = require('node:url');

const modules = Promise.all(
    ['standing-orders', 'i18n'].map(
        (name) =>
            import(pathToFileURL(path.resolve(__dirname, `../../build/generated/frontend/assets/web/app/${name}.js`)))
    )
);
const reasons = [
    'WAITING_FIRST_READ',
    'READ_FAILED',
    'WAITING_FRESH_READ_AFTER_JOB',
    'WAITING_READ_FOR_NEW_RESOURCES',
    'MISSING_INGREDIENTS',
    'CALCULATION_FAILED',
    'CALCULATION_TIMED_OUT',
    'SUBMIT_REJECTED',
    'SUBMIT_ERROR',
    'MACHINE_CPU_TOO_SMALL',
    'UNEXPECTED_ERROR',
    'INVALID_DEFINITION',
    'CAPABILITY_UNAVAILABLE',
    'UNKNOWN_RESOURCE',
    'AMBIGUOUS_RESOURCE',
    'NOT_CRAFTABLE',
    'EMITTER_BACKED',
    'AMOUNT_OVERFLOW',
    'NOTHING_TO_ORDER',
    'NO_IDLE_CPU',
    'NO_IDLE_MACHINE_CPU',
    'NO_IDLE_PLAYER_CPU',
    'SELECTED_CPU_UNAVAILABLE',
    'CALCULATION_SLOTS_FULL'
];
const runtime = (extra) => ({
    status: 'IDLE',
    reason: null,
    resource: null,
    path: null,
    submitError: null,
    missing: [],
    changedAt: 0,
    lastSubmittedAmount: 0,
    nextCheckAt: 0,
    craftingSince: 0,
    ...extra
});

test('status reasons render localized explanations with the resource and option filled in', async () => {
    const [{ statusExplanation }, { createI18n }] = await modules;
    const i18n = createI18n();
    const resources = { quartz: { displayName: '§bCertus Quartz' } };
    const messages = ['en', 'pl'].map((language) => {
        const locale = i18n.forLanguage(language);
        const texts = new Map();
        for (const reason of reasons) {
            const input = runtime({ reason, resource: 'quartz', path: 'action.options.lightMode' });
            const text = statusExplanation(input, resources, locale).reason;
            assert.ok(text && !text.includes(reason) && !text.includes('{'), language + ' ' + reason + ': ' + text);
            texts.set(reason, text);
        }
        const ambiguous = texts.get('AMBIGUOUS_RESOURCE');
        assert.ok(ambiguous.includes('Certus Quartz') && !ambiguous.includes('§'), ambiguous);
        assert.ok(texts.get('CAPABILITY_UNAVAILABLE').includes(locale.common('craftingLightMode')));
        assert.equal(new Set(texts.values()).size, reasons.length, language + ' should distinguish each listed reason');
        return texts;
    });
    for (const reason of reasons)
        assert.notEqual(messages[0].get(reason), messages[1].get(reason), reason + ' should have a Polish translation');
});

test('the crafting system error is passed on as it came, and an unknown or absent reason adds no text', async () => {
    const [{ statusExplanation }, { createI18n }] = await modules;
    const locale = createI18n().forLanguage('pl');
    const rejected = statusExplanation(
        runtime({ status: 'SUBMIT_FAILED', reason: 'SUBMIT_REJECTED', submitError: 'No suitable CPU found.' }),
        {},
        locale
    );
    assert.equal(rejected.submitError, 'No suitable CPU found.');
    assert.equal(statusExplanation(runtime({ reason: 'SOMETHING_NEW' }), {}, locale).reason, null);
    assert.equal(statusExplanation(runtime({}), {}, locale).reason, null);
});
