import { archiveHref, historyHref, isArchive, trackingCatalogHref, trackingTabLinks } from '../../app/router.js';
import type { ThemeState, Translator } from '../../app/theme-api.js';
import type { ArchivedGrid } from '../../app/api-types.js';
import { element } from './dom.js';
import { renderMinecraftText } from './minecraft-text.js';

function networkKey(key: string, t: Translator['common']) {
    const group = element('div', '', 'archive-key');
    const details = element('details');
    const summary = element('summary', key.slice(0, 6) + '…' + key.slice(-4));
    const full = element('code', key);
    details.append(summary, full);
    const copy = element('button', t('archiveCopy'));
    const feedback = element('span');
    feedback.role = 'status';
    copy.onclick = async () => {
        try {
            await navigator.clipboard.writeText(key);
            feedback.textContent = t('archiveCopied');
        } catch {
            details.open = true;
            feedback.textContent = t('archiveManual');
        }
    };
    group.append(details, copy, feedback);
    return group;
}

function timestamp(value: number, locale: Translator) {
    const time = element('time', locale.dateTime(value));
    time.dateTime = new Date(value).toISOString();
    return time;
}

function networkRow(row: ArchivedGrid, state: ThemeState, locale: Translator, search: string) {
    const t = locale.common;
    const limits = state.archive.limits;
    const live = state.gridStatus === 'ready' && state.grids.some((g) => g.key === row.key);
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
    if (live) {
        const open = element('a', t('archiveOpenLive'));
        open.href = `#/grids/${encodeURIComponent(row.key)}/items`;
        identity.append(open);
    }
    identity.append(networkKey(row.key, t));
    const dates = element('dl', '', 'archive-dates');
    function date(label: string, value: number | null) {
        const data = element('div');
        const content = element('dd');
        if (value == null) content.textContent = '—';
        else content.append(timestamp(value, locale));
        data.append(element('dt', t(label)), content);
        dates.append(data);
    }
    const jobLatest = row.lastCrafted != null && (until === null || row.lastCrafted > until);
    if (jobLatest) date('archiveJob', row.lastCrafted);
    date('archiveLast', until);
    if (!jobLatest && row.lastCrafted != null) date('archiveJob', row.lastCrafted);
    date('archiveFirst', row.firstObserved);
    const metrics = element('div', '', 'archive-metrics');
    function meter(
        label: string,
        count: number,
        limit: number | undefined,
        days: number,
        href: string,
        latest?: number | null
    ) {
        const group = element('div');
        const name = element('a', t(label));
        name.href = href;
        const value = limit ? t('archiveBudget', { count, max: limit }) : locale.number(count);
        const amount = element('span', t(label === 'history' ? 'archiveJobs' : 'archiveRows', { amount: value }));
        group.append(name, amount);
        if (limit) {
            const bar = element('meter');
            bar.setAttribute('aria-label', name.textContent!);
            bar.max = limit;
            bar.value = count;
            group.append(bar);
        }
        const retention = element('small', t('archiveAge') + ' · ' + t('archiveDays', { days }));
        if (latest != null) retention.append(' · ', timestamp(latest + days * 86400000, locale));
        group.append(retention);
        metrics.append(group);
    }
    meter(
        'archiveStorage',
        row.rowCount,
        limits?.historyMaxRowsPerGrid,
        row.retentionDays,
        trackingCatalogHref(row.key, { archive: true, until, sort: 'NAME' }),
        until
    );
    meter(
        'archiveDevices',
        row.deviceRowCount,
        limits?.deviceHistoryMaxRowsPerGrid,
        row.retentionDays,
        trackingCatalogHref(row.key, { archive: true, devices: true, until })
    );
    meter(
        'history',
        row.craftingCount,
        limits?.historyMaxJobsPerGrid,
        row.craftingRetentionDays,
        historyHref(row.key, null, true),
        row.lastCrafted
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
        devices = element('a'),
        crafting = element('a');
    context.append(back, network, stamp, tracking, devices, crafting);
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
                const tabs =
                    route.view === 'tracking' ? trackingTabLinks(route, state.resourceHistory.rangeMillis) : null;
                tracking.href =
                    tabs?.resources ??
                    trackingCatalogHref(route.gridKey, {
                        archive: true,
                        sort: 'NAME',
                        until: row?.lastObserved
                    });
                tracking.textContent = locale.t('trackingResources');
                devices.href =
                    tabs?.devices ??
                    trackingCatalogHref(route.gridKey, {
                        archive: true,
                        devices: true,
                        until: row?.lastObserved
                    });
                devices.textContent = locale.t('trackingDevices');
                crafting.href = historyHref(route.gridKey, null, true);
                crafting.textContent = t('history');
                const active = !tabs ? crafting : tabs.showDevices ? devices : tracking;
                for (const link of [tracking, devices, crafting]) {
                    if (link === active) link.setAttribute('aria-current', 'page');
                    else link.removeAttribute('aria-current');
                }
            }
            lastRoute = route;
        }
    };
}
