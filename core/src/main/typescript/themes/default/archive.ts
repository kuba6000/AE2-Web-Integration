import { archiveHref, historyHref, isArchive, trackingCatalogHref } from '../../app/router.js';
import type { ThemeState, Translator } from '../../app/theme-api.js';
import type { ArchivedGrid } from '../../app/api-types.js';
import { element } from './dom.js';
import { renderMinecraftText } from './minecraft-text.js';

function networkRow(row: ArchivedGrid, state: ThemeState, locale: Translator, search: string) {
    const t = locale.common;
    const limits = state.archive.limits;
    const live = state.grids.some((g) => g.key === row.key);
    const li = element('li');
    const identity = element('div', '', 'archive-identity');
    const link = element('a');
    const until = row.lastObserved;
    link.href = trackingCatalogHref(row.key, {
        archive: true,
        until,
        sort: 'NAME',
        search: row.resourceMatch ? search : ''
    });
    link.append(renderMinecraftText(row.name || t('archiveUnnamed')));
    const badge = element(
        'span',
        t(state.gridStatus !== 'ready' ? 'archiveUnknown' : live ? 'archiveLive' : 'archiveOffline'),
        'archive-badge'
    );
    if (live) badge.classList.add('available');
    identity.append(link, badge);
    if (row.resourceMatch) identity.append(element('span', t('archiveMatch'), 'archive-badge'));
    identity.append(element('code', row.key));
    const dates = element('dl', '', 'archive-dates');
    for (const [label, value] of [
        ['archiveFirst', row.firstObserved],
        ['archiveLast', row.lastObserved]
    ] as const) {
        const data = element('div');
        data.append(element('dt', t(label)), element('dd', value === null ? '—' : locale.dateTime(value)));
        dates.append(data);
    }
    const metrics = element('div', '', 'archive-metrics');
    function meter(label: string, count: number, limit: number | undefined, days: number, href: string) {
        const group = element('div');
        const name = element('a', t(label));
        name.href = href;
        const amount = element('span', limit ? t('archiveBudget', { count, max: limit }) : locale.number(count));
        group.append(name, amount);
        if (limit) {
            const bar = element('meter');
            bar.setAttribute('aria-label', name.textContent!);
            bar.max = limit;
            bar.value = count;
            group.append(bar);
        }
        group.append(element('small', t('archiveDays', { days })));
        metrics.append(group);
    }
    meter(
        'archiveStorage',
        row.rowCount,
        limits?.historyMaxRowsPerGrid,
        row.retentionDays,
        trackingCatalogHref(row.key, { archive: true, until, sort: 'NAME' })
    );
    meter(
        'archiveDevices',
        row.deviceRowCount,
        limits?.deviceHistoryMaxRowsPerGrid,
        row.retentionDays,
        trackingCatalogHref(row.key, { archive: true, devices: true, until })
    );
    meter(
        'archiveCrafting',
        row.craftingCount,
        limits?.historyMaxJobsPerGrid,
        row.craftingRetentionDays,
        historyHref(row.key, null, true)
    );
    li.append(identity, dates, metrics);
    return li;
}

export function createArchiveView(host: HTMLElement) {
    const panel = element('section', '', 'server-archive page-view');
    const heading = element('div', '', 'terminal-heading');
    const title = element('h2');
    heading.append(title);
    const intro = element('p', '', 'hint');
    const form = element('form', '', 'archive-search');
    const input = element('input');
    input.type = 'search';
    input.maxLength = 256;
    const submit = element('button');
    submit.type = 'submit';
    form.append(input, submit);
    form.onsubmit = (event) => {
        event.preventDefault();
        location.hash = archiveHref(input.value.trim());
    };
    const status = element('p', '', 'history-status');
    status.role = 'status';
    const scroll = element('div', '', 'terminal-scroll');
    scroll.tabIndex = 0;
    const list = element('ul', '', 'archive-list');
    const pages = element('nav', '', 'settings-actions');
    const first = element('a'),
        next = element('a');
    pages.append(first, next);
    scroll.append(list, pages);
    panel.append(heading, intro, form, status, scroll);
    const context = element('nav', '', 'archive-context');
    const back = element('a'),
        network = element('strong'),
        stamp = element('small'),
        tracking = element('a'),
        crafting = element('a');
    context.append(back, network, stamp, tracking, crafting);
    host.append(context, panel);
    let lastRoute: ThemeState['route'] | undefined;
    let previousRows: ThemeState['archive']['rows'] | undefined;
    let previousLocale: Translator | undefined;
    let previousGrids: ThemeState['grids'] | undefined;
    let previousStatus: ThemeState['gridStatus'] | undefined;
    return {
        render(state: ThemeState, locale: Translator) {
            const { route, archive } = state;
            const t = locale.common;
            panel.hidden = route.view !== 'archive';
            context.hidden = !isArchive(route) || !route.gridKey;
            if (route.view === 'archive') {
                if (lastRoute !== route) {
                    input.value = route.search;
                    scroll.scrollTop = 0;
                }
                title.textContent = t('archive');
                intro.textContent = t('archiveIntro');
                input.placeholder = t('archiveSearch');
                input.setAttribute('aria-label', input.placeholder);
                submit.textContent = locale.t('trackingSearchAction');
                status.textContent = archive.error
                    ? t(archive.error)
                    : archive.status === 'loading'
                      ? t('loading')
                      : archive.rows.length
                        ? ''
                        : t('archiveEmpty');
                status.hidden = !status.textContent;
                if (
                    previousRows !== archive.rows ||
                    previousLocale !== locale ||
                    previousGrids !== state.grids ||
                    previousStatus !== state.gridStatus
                ) {
                    list.replaceChildren(...archive.rows.map((row) => networkRow(row, state, locale, route.search)));
                    previousRows = archive.rows;
                    previousLocale = locale;
                    previousGrids = state.grids;
                    previousStatus = state.gridStatus;
                }
                first.href = archiveHref(route.search);
                first.hidden = !route.after;
                first.textContent = t('archiveFirstPage');
                next.href = archiveHref(route.search, archive.nextAfter);
                next.hidden = !archive.nextAfter;
                next.textContent = t('nextPage');
                pages.hidden = first.hidden && next.hidden;
            } else if (!context.hidden && route.gridKey) {
                const row = archive.rows.find((grid) => grid.key === route.gridKey);
                back.href = archive.returnHref;
                back.textContent = '← ' + t('archiveReturn');
                network.replaceChildren(renderMinecraftText(row?.name || route.gridKey));
                const until =
                    route.view === 'tracking'
                        ? route.itemKey === null
                            ? route.until
                            : state.resourceHistory.until
                        : null;
                stamp.textContent =
                    t('archiveReadOnly') + (until ? ' · ' + t('archiveWindow', { date: locale.dateTime(until) }) : '');
                tracking.href = trackingCatalogHref(route.gridKey, {
                    archive: true,
                    sort: 'NAME',
                    until: row?.lastObserved
                });
                tracking.textContent = t('archiveStorage');
                crafting.href = historyHref(route.gridKey, null, true);
                crafting.textContent = t('archiveCrafting');
                tracking.hidden = route.view === 'tracking';
                crafting.hidden = route.view === 'history' && route.entryId === null;
            }
            lastRoute = route;
        }
    };
}
