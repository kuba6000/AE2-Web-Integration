import type { ThemeApplication, ThemeSettings, ThemeState, Translator } from '../../app/theme-api.js';
import { createPinActions } from './pin-actions.js';
import { resourceDevices, trackingCatalogHref, trackingHref } from '../../app/router.js';
import { deviceRow, unattributedRow } from './tracking-catalog.js';
import { createTrackingChart } from './tracking-chart.js';
import { renderMinecraftText } from './minecraft-text.js';
import { element } from './dom.js';
import { createResourceIcon, paintResourceIcon } from './resource-icon.js';
import { flowOperationLines } from './flow-operations.js';

function renderTotals(
    totals: HTMLElement,
    history: ThemeState['resourceHistory'],
    locale: Translator,
    language: string
) {
    const baseline = history.baseline;
    let stock = baseline?.resource && baseline.observedAt <= history.until ? BigInt(baseline.resource.quantity) : null;
    let generation = baseline?.generation;
    let initial = baseline && baseline.observedAt <= history.from ? stock : null;
    let stockObserved = false;
    let flowObserved = false;
    let input = 0n,
        output = 0n,
        inputOperations = 0n,
        outputOperations = 0n;
    for (const point of history.points) {
        if (point.observedAt > history.until) break;
        if (point.kind === 'GAP' || (generation != null && generation !== point.generation)) {
            stock = null;
            stockObserved = false;
        }
        generation = point.generation;
        if (point.kind === 'STOCK' && point.resource) stock = BigInt(point.resource.quantity);
        // Stock is absolute at the lower bound. Transfer intervals ending there belong to the previous period.
        if (point.observedAt <= history.from) {
            initial = stock;
            continue;
        }
        if (point.kind === 'STOCK' || point.kind === 'OBSERVATION') stockObserved = true;
        if (point.kind === 'FLOW_OBSERVATION') flowObserved = true;
        if (point.kind === 'FLOW') {
            flowObserved = true;
            input += BigInt(point.input);
            output += BigInt(point.output);
            inputOperations += BigInt(point.inputOperations);
            outputOperations += BigInt(point.outputOperations);
        }
    }
    if (history.truncated) initial = null;
    if (!stockObserved) stock = null;
    const change = stock !== null && initial !== null ? stock - initial : null;
    const compact = new Intl.NumberFormat(language, { notation: 'compact', maximumFractionDigits: 1 });
    const metric = (label: string, value: bigint | null, signed = false) => {
        const row = element('div');
        const count = element('strong');
        const sign = signed && value !== null && value > 0n ? '+' : '';
        const exact = value === null ? '—' : sign + locale.number(value);
        if (signed && value !== null && value !== 0n)
            count.className = value > 0n ? 'tracking-positive' : 'tracking-negative';
        count.append(
            element('span', exact, 'tracking-count-full'),
            element('span', value === null ? '—' : sign + compact.format(value), 'tracking-count-short')
        );
        count.setAttribute('aria-label', exact);
        count.title = exact;
        row.append(element('span', label), count);
        return row;
    };
    const inventory = element('div', '', 'tracking-balance');
    inventory.append(
        metric(locale.t('trackingInitialStock'), initial),
        metric(locale.t('trackingFinalStock'), stock),
        metric(locale.t('trackingStockChange'), change, true)
    );
    const transfers = element('div', '', 'tracking-balance');
    transfers.append(
        metric(locale.t('trackingTotalInflow'), flowObserved ? input : null),
        metric(locale.t('trackingTotalOutflow'), flowObserved ? output : null),
        metric(locale.t('trackingNetFlow'), flowObserved ? input - output : null, true)
    );
    totals.replaceChildren(inventory, transfers);
    if (flowObserved)
        totals.append(...flowOperationLines(inputOperations.toString(), outputOperations.toString(), null, locale));
}

export function createResourceHistoryView(
    host: HTMLElement,
    application: ThemeApplication,
    settings: ThemeSettings,
    full = false
) {
    const section = element('section', '', full ? 'tracking-view' : 'resource-history');
    section.hidden = true;
    const heading = element('h2');
    const resourceName = element('h2', '', 'tracking-resource-name');
    const resourceIcon = createResourceIcon();
    const iconHost = element('div', '', 'tracking-resource');
    iconHost.append(resourceIcon, resourceName);
    const resourceKey = element('p', '', 'tracking-key');
    const toolbar = element('div', '', 'tracking-toolbar');
    const rangeLabel = element('label');
    const range = element('select');
    for (const [value, text] of [
        [900000, '15 min'],
        [3600000, '1 h'],
        [86400000, '24 h'],
        [604800000, '7 d'],
        [1296000000, '15 d']
    ] as const) {
        const option = element('option', text);
        option.value = String(value);
        range.append(option);
    }
    range.addEventListener('change', () => void application.resourceHistory.range(Number(range.value)));
    const rangeText = element('span');
    rangeLabel.append(rangeText, range);
    const modeLabel = element('label');
    const modeText = element('span');
    const mode = element('select');
    for (const value of ['pixel', 'smooth']) {
        const option = element('option');
        option.value = value;
        mode.append(option);
    }
    mode.value = settings.get('chartStroke', 'pixel') === 'smooth' ? 'smooth' : 'pixel';
    modeLabel.append(modeText, mode);
    const details = element('details', '', 'tracking-chart-details');
    const summary = element('summary');
    details.append(summary, modeLabel, resourceKey);
    const scopeText = element('p', '', 'tracking-chart-scope');
    const reset = element('button');
    reset.type = 'button';
    reset.hidden = true;
    const devices = element('a');
    toolbar.append(rangeLabel, reset);
    const breakdown = element('section', '', 'tracking-breakdown');
    const breakdownHeading = element('h3');
    const breakdownBar = element('div', '', 'terminal-heading');
    const interval = element('p', '', 'tracking-device-interval');
    const breakdownHelp = element('p', '', 'catalog-help');
    const breakdownStatus = element('p', '', 'history-status');
    breakdownStatus.role = 'status';
    const rankedDevices = element('ol', '', 'history-list catalog-list');
    const extra = element('ul', '', 'history-list catalog-list');
    breakdownBar.append(breakdownHeading, devices);
    breakdown.append(breakdownBar, interval, breakdownHelp, breakdownStatus, rankedDevices, extra);
    let shownDevices: ThemeState['trackingCatalog']['devices'] | undefined;
    let shownUnattributed: ThemeState['trackingRelated']['unattributed'] | undefined;
    let shownScopeLabel: string | undefined;
    let shownBack = '';
    let shownLocale: Translator | undefined;
    let shownItem: string | undefined;
    let chartOffset = 0;
    let restoreOffset = false;
    function rememberOffset() {
        if (!restoreOffset && !section.hidden) chartOffset = host.scrollTop;
    }
    if (full) host.addEventListener('scroll', rememberOffset);
    const status = element('p', '', 'hint');
    status.role = 'status';
    const chartHost = element('div', '', 'tracking-chart');
    chartHost.role = 'img';
    const totals = element('div', '', 'tracking-totals');
    const help = element('p', '', 'hint');
    const link = element('a', '', 'tracking-open');
    const back = element('a', '', 'tracking-back');
    const jump = element('button', '', 'tracking-jump');
    jump.type = 'button';
    breakdownHeading.tabIndex = -1;
    jump.onclick = () => {
        breakdownHeading.focus({ preventScroll: true });
        breakdown.scrollIntoView({ block: 'start' });
    };
    const pins = createPinActions(application);
    if (full) {
        iconHost.append(back, pins.element);
        toolbar.append(jump, details);
        section.append(iconHost, toolbar, status, scopeText, totals, chartHost, breakdown, help);
    } else {
        const headingBar = element('div', '', 'terminal-heading');
        headingBar.append(heading);
        section.append(headingBar, status, chartHost, link);
    }
    host.append(section);
    let displayInterval = 5000;
    const updateHelp = () => {
        if (lastLocale)
            help.textContent = lastLocale.t('trackingChartHelp', { period: lastLocale.duration(displayInterval) });
    };
    const chart = createTrackingChart(chartHost, !full, (millis, zoomed) => {
        reset.hidden = !zoomed;
        displayInterval = millis;
        updateHelp();
    });
    const icons = application.icons.observe(section, paintResourceIcon);
    reset.addEventListener('click', () => chart.resetZoom());
    let lastState: ThemeState, lastLocale: Translator;
    let totalsPoints: ThemeState['resourceHistory']['points'] | undefined;
    let totalsLocale: Translator | undefined;
    let lastShowIcons = false;
    mode.addEventListener('change', () => {
        settings.set('chartStroke', mode.value);
        render(lastState, lastLocale, lastShowIcons);
    });
    function render(state: ThemeState, locale: Translator, showIcons = false) {
        lastShowIcons = showIcons;
        lastState = state;
        lastLocale = locale;
        const active = full
            ? state.route.view === 'tracking' && state.route.itemKey !== null
            : state.route.view === 'items' && !!state.selected?.itemKey;
        section.hidden = !active;
        if (!active) {
            restoreOffset = chartOffset > 0;
            return;
        }
        const itemKey = state.route.view === 'tracking' ? state.route.itemKey : state.selected?.itemKey;
        if (full && itemKey)
            resourceKey.replaceChildren(element('span', `${locale.t('resourceKey')}:`), ' ', element('code', itemKey));
        const history = state.resourceHistory;
        const archive = state.route.view === 'tracking' && state.route.archive;
        if (full) pins.render(state, locale, state.route.gridKey, archive || history.error ? null : (itemKey ?? null));
        const hasStock =
            !!history.baseline?.resource || history.points.some((point) => point.kind === 'STOCK' && point.resource);
        const historicalResource =
            [...history.points].reverse().find((point) => point.resource?.itemKey === itemKey)?.resource ??
            history.baseline?.resource;
        const listedResource =
            full && !historicalResource && history.status !== 'error'
                ? state.trackingCatalog.resources.find((entry) => entry.itemKey === itemKey)
                : undefined;
        const resource =
            historicalResource ??
            listedResource ??
            (history.status !== 'error' && state.selected?.itemKey === itemKey ? state.selected : null);
        const iconMetadata = historicalResource
            ? history.icons
            : listedResource
              ? state.trackingCatalog.icons
              : state.itemIcons;
        heading.textContent = locale.t('trackingStockTrend', { period: locale.duration(3600000) });
        resourceIcon.hidden = !showIcons;
        icons.update(
            full && showIcons && resource ? [{ element: iconHost, icon: resource.icon ?? null }] : [],
            iconMetadata
        );
        resourceName.replaceChildren(
            ...(resource ? [renderMinecraftText(resource.displayName)] : [document.createTextNode(itemKey ?? '')])
        );
        const catalog =
            state.route.view === 'tracking' && state.route.itemKey !== null ? state.route.catalog : undefined;
        if (full && itemKey && state.route.view === 'tracking') {
            const { gridKey, archive } = state.route;
            const identity = trackingHref(gridKey, itemKey, undefined, undefined, archive);
            if (shownItem !== identity) {
                restoreOffset = false;
                chartOffset = host.scrollTop = 0;
                shownItem = identity;
            }
            const minutes = history.rangeMillis / 60000;
            const parent = trackingHref(
                gridKey,
                itemKey,
                catalog,
                catalog?.minutes === minutes ? undefined : history.rangeMillis,
                archive,
                state.route.until
            );
            const related = state.trackingRelated;
            const scope = {
                ...resourceDevices(gridKey, itemKey, history.rangeMillis, history.until, archive),
                scopeLabel: resource?.displayName
            };
            range.value = String(history.rangeMillis);
            jump.textContent = locale.t('trackingDevices');
            summary.textContent = locale.t('trackingChartDetails');
            scopeText.textContent = locale.t('trackingGridHistory', {
                period: range.selectedOptions[0].text
            });
            breakdownHeading.textContent = locale.t('trackingMovingDevices');
            const duration = scope.minutes * 60000;
            const end = related.windowEnd;
            interval.hidden = end === null;
            if (end !== null) {
                const timestamp = (value: number) => {
                    const time = element('time', locale.dateTime(value));
                    time.dateTime = new Date(value).toISOString();
                    return time;
                };
                interval.replaceChildren(timestamp(Math.max(0, end - duration)), ' – ', timestamp(end));
            }
            breakdownHelp.textContent =
                (duration < history.rangeMillis ? locale.t('trackingDeviceLimit') + ' ' : '') +
                locale.t('trackingBreakdown');
            devices.textContent = locale.t('trackingAllInitiators');
            devices.href = trackingCatalogHref(gridKey, {
                ...scope,
                devices: true,
                until: end ?? (history.status === 'ready' ? history.until : null),
                back: parent
            });
            const unattributed = history.status === 'ready' && end === history.until ? related.unattributed : null;
            if (shownUnattributed !== unattributed || shownLocale !== locale) {
                shownUnattributed = unattributed;
                const row = unattributed && unattributedRow(unattributed, locale);
                extra.hidden = !row;
                extra.replaceChildren(...(row ? [row] : []));
            }
            rankedDevices.hidden = !related.devices.length;
            const grid =
                !related.devices.length && !archive && state.gridStatus === 'ready'
                    ? state.grids.find((entry) => entry.key === gridKey)
                    : undefined;
            const disabled = grid?.isFlowTracked === false || grid?.deviceFlowTracked === false;
            breakdownStatus.textContent = related.error
                ? locale.common(related.error)
                : related.status !== 'ready'
                  ? locale.common('loading')
                  : !related.devices.length
                    ? locale.t(
                          disabled
                              ? 'trackingDeviceOff'
                              : related.hasDeviceHistory === false
                                ? 'trackingNoDevices'
                                : 'trackingDevicesEmpty'
                      )
                    : '';
            breakdownStatus.hidden = !breakdownStatus.textContent;
            if (
                shownDevices !== related.devices ||
                shownScopeLabel !== scope.scopeLabel ||
                shownBack !== parent ||
                shownLocale !== locale
            ) {
                shownDevices = related.devices;
                shownScopeLabel = scope.scopeLabel;
                shownBack = parent;
                shownLocale = locale;
                rankedDevices.replaceChildren(
                    ...related.devices.map((device) => deviceRow(device, scope, parent, related.windowEnd, locale))
                );
            }
            back.textContent =
                '← ' +
                (catalog?.deviceId
                    ? locale.t('trackingDeviceResources')
                    : catalog || archive
                      ? locale.t('trackingResources')
                      : locale.common('terminal'));
            back.href =
                catalog || archive
                    ? trackingCatalogHref(gridKey, { ...catalog, archive, until: state.route.until })
                    : `#/grids/${encodeURIComponent(gridKey)}/items`;
        }
        link.textContent = locale.t('viewTracking');
        link.href = trackingHref(state.route.gridKey!, itemKey!);
        rangeText.textContent = locale.t('trackingRange');
        modeText.textContent = locale.t('trackingStroke');
        mode.options[0].textContent = locale.t('trackingPixel');
        mode.options[1].textContent = locale.t('trackingSmooth');
        reset.textContent = locale.t('trackingResetZoom');
        let message = '';
        if (history.status === 'idle') {
            const error = full && !archive && (state.gridError ?? state.trackingRelated.error);
            message = locale.common(error || 'loading');
        } else if (history.status === 'loading') message = locale.common('loading');
        else if (history.error) message = locale.common(history.error);
        else if (!history.points.length && !history.baseline?.resource) message = locale.common('resourceHistoryEmpty');
        else if (!full && !hasStock && history.status === 'ready') message = locale.t('trackingNoStock');
        if (history.status === 'ready') {
            if (!archive && !history.enabled) message += ` ${locale.common('resourceHistoryDisabled')}`;
            if (history.truncated) message += ` ${locale.common('resourceHistoryTruncated')}`;
        }
        status.textContent = message.trim();
        status.hidden = !message;
        chartHost.hidden =
            history.status !== 'ready' ||
            (!history.points.length && !history.baseline?.resource) ||
            (!full && !hasStock);
        chartHost.setAttribute('aria-label', locale.t(full ? 'trackingChart' : 'trackingStockHistory'));
        help.hidden = chartHost.hidden;
        if (chartHost.hidden) reset.hidden = true;
        updateHelp();
        scopeText.hidden = totals.hidden = !full || history.status !== 'ready';
        // A successful history request replaces the points array together with the window and baseline.
        if (!totals.hidden && (totalsPoints !== history.points || totalsLocale !== locale)) {
            renderTotals(totals, history, locale, state.preferences.language);
            totalsPoints = history.points;
            totalsLocale = locale;
        }
        if (!chartHost.hidden)
            chart.render(history, locale, settings.get('chartStroke', 'pixel') !== 'smooth', itemKey!);
        // Both asynchronous results contribute to the chart pane's scroll height.
        if (
            full &&
            restoreOffset &&
            (history.status === 'ready' || history.status === 'error') &&
            (state.trackingRelated.status === 'ready' || state.trackingRelated.status === 'error')
        ) {
            host.scrollTop = chartOffset;
            restoreOffset = false;
        }
    }
    return {
        render,
        dispose: () => {
            host.removeEventListener('scroll', rememberOffset);
            chart.dispose();
            icons.dispose();
        }
    };
}
