import type { ThemeApplication, ThemeState, Translator } from '../../app/theme-api.js';
import type { HistoricalResource, TrackingDevice } from '../../app/api-types.js';
import type { IconTarget } from '../../app/icons.js';
import { registryId } from '../../app/resource-helpers.js';
import {
    catalogSortRequiresType,
    parentDevices,
    isDeviceSort,
    trackingCatalogHref,
    trackingMinutes,
    trackingHref,
    type TrackingCatalogLocation
} from '../../app/router.js';
import { element } from './dom.js';
import { renderMinecraftText } from './minecraft-text.js';
import { createResourceIcon, paintResourceIcon } from './resource-icon.js';

type Catalog = ThemeState['trackingCatalog'];
type CatalogRoute = Extract<ThemeState['route'], { itemKey: null }>;
const sorts = ['OPERATIONS', 'INPUT', 'OUTPUT', 'INSERTS', 'EXTRACTS', 'STOCK', 'RECENT', 'NAME', 'NAME_DESC'] as const;
const types = ['', 'ITEM', 'FLUID', 'OTHER'] as const;
const periods = ['15', '60', '1440'] as const;

function selectField<T extends string>(values: readonly T[]) {
    const label = element('label');
    const caption = element('span');
    const select = element('select');
    const options = values.map((value) => {
        const option = element('option');
        option.value = value;
        select.append(option);
        return option;
    });
    label.append(caption, select);
    return {
        label,
        select,
        render(name: string, translate: (value: T) => string) {
            caption.textContent = name;
            options.forEach((option, i) => (option.textContent = translate(values[i])));
        }
    };
}

/** Only the fractional part is converted to Number; a large whole-unit rate stays exact. */
function perMinute(count: bigint, minutes: number, numbers: Intl.NumberFormat): string {
    const divisor = BigInt(minutes);
    const thousandths = (count * 1000n + divisor / 2n) / divisor;
    const fraction = Number(thousandths % 1000n) / 1000;
    const suffix = fraction
        ? numbers
              .formatToParts(fraction)
              .filter((part) => part.type === 'decimal' || part.type === 'fraction')
              .map((part) => part.value)
              .join('')
        : '';
    return numbers.format(thousandths / 1000n) + suffix;
}

export function deviceRow(
    device: TrackingDevice,
    route: Pick<CatalogRoute, 'gridKey' | 'archive' | 'minutes' | 'sort' | 'resourceKey'>,
    back: string,
    until: number | null,
    locale: Translator,
    numbers: Intl.NumberFormat,
    compact = false
) {
    const row = element('li');
    const link = element('a');
    const identity = element('div', '', 'catalog-identity');
    const name = element('span', '', 'history-name');
    name.append(renderMinecraftText(device.name || device.type));
    const locationText = [
        device.dimension,
        `${device.x}, ${device.y}, ${device.z}`,
        device.side === 'NONE' ? null : device.side
    ]
        .filter(Boolean)
        .join(' · ');
    identity.append(name, element('small', device.name ? device.type + ' · ' + locationText : locationText));
    link.href = trackingCatalogHref(route.gridKey, {
        archive: route.archive,
        deviceId: device.deviceId,
        minutes: route.minutes,
        until,
        sort: route.sort === 'OPERATIONS' ? 'NAME' : route.sort,
        scopeLabel: [device.name, device.type, locationText].filter(Boolean).join(' · '),
        back
    });
    link.append(identity);
    row.append(link);
    if (compact) return row;
    const stats = element('dl', '', 'catalog-stats');
    const metric = (key: string, value: bigint | null) => {
        const group = element('div', '', route.sort === key ? 'catalog-ranked' : '');
        group.append(
            element('dt', locale.t('trackingTotal' + key)),
            element('dd', value === null ? '—' : numbers.format(value))
        );
        stats.append(group);
    };
    const inserts = BigInt(device.inputOperations),
        extracts = BigInt(device.outputOperations);
    metric('OPERATIONS', inserts + extracts);
    metric('INSERTS', inserts);
    metric('EXTRACTS', extracts);
    if (route.resourceKey) {
        metric('INPUT', device.input == null ? null : BigInt(device.input));
        metric('OUTPUT', device.output == null ? null : BigInt(device.output));
    }
    link.append(stats);
    return row;
}

function resourceRow(
    resource: HistoricalResource,
    catalog: Catalog,
    route: CatalogRoute,
    locale: Translator,
    numbers: Intl.NumberFormat,
    showIcons: boolean,
    compact: boolean,
    chartRange?: number
) {
    const key = resource.itemKey;
    const row = element('li');
    const link = element('a');
    link.href = trackingHref(route.gridKey, key, route, chartRange, route.archive);
    const product = element('div', '', 'tracking-resource');
    if (showIcons && resource.icon) product.append(createResourceIcon());
    const identity = element('div', '', 'catalog-identity');
    const name = element('span', '', 'history-name');
    name.append(renderMinecraftText(resource.displayName));
    const id = registryId(resource);
    identity.append(name);
    if (id) identity.append(element('small', id));
    product.append(identity);
    link.append(product);
    row.append(link);
    if (compact) return { row, link };
    const stats = element('dl', '', 'catalog-stats');
    const add = (label: string, value: string, detail?: string, active = false) => {
        const group = element('div');
        if (active) group.className = 'catalog-ranked';
        const metric = element('dd', value);
        if (detail) metric.title = detail;
        group.append(element('dt', label), metric);
        stats.append(group);
        return group;
    };
    if (!route.deviceId) {
        const stock = catalog.stock[key];
        const quantity = stock ? numbers.format(BigInt(stock.quantity)) : '—';
        const sampled = stock ? locale.dateTime(stock.observedAt) : locale.t('trackingNoStockSample');
        const stockMetric = add(locale.t('trackingStock'), quantity, sampled, route.sort === 'STOCK');
        if (stock) {
            const time = element('time', locale.dateTime(stock.observedAt, Date.now()));
            time.dateTime = new Date(stock.observedAt).toISOString();
            time.title = sampled;
            const when = element('dd');
            when.append(time);
            stockMetric.append(when);
        }
    }
    const totals = catalog.activity[key];
    for (const [field, sort] of [
        ['input', 'INPUT'],
        ['output', 'OUTPUT'],
        ['inputOperations', 'INSERTS'],
        ['outputOperations', 'EXTRACTS']
    ] as const) {
        const count = totals?.[field];
        // Rates are rounded for display; the API sorts exact totals and the tooltip retains them.
        const rate = count == null ? '—' : perMinute(BigInt(count), route.minutes, numbers);
        const detail =
            count == null
                ? locale.t('trackingNoFlowSample')
                : locale.t('trackingWindowTotal', { total: numbers.format(BigInt(count)) });
        add(locale.t('trackingMetric' + sort), rate, detail, sort === route.sort);
    }
    link.append(stats);
    if (route.sort === 'RECENT' && catalog.lastObservedAt[key] != null) {
        link.append(
            element(
                'small',
                locale.t('trackingLastSeen', { time: locale.dateTime(catalog.lastObservedAt[key]) }),
                'catalog-last-seen'
            )
        );
    }
    if (!route.deviceId) {
        const devices = element('a', locale.t('trackingInitiators'), 'catalog-initiators');
        devices.setAttribute('aria-description', resource.displayName);
        devices.href = trackingCatalogHref(route.gridKey, {
            archive: route.archive,
            devices: true,
            resourceKey: key,
            scopeLabel: resource.displayName,
            minutes: route.minutes,
            until: catalog.windowEnd,
            back: location.hash
        });
        row.append(devices);
    }
    return { row, link };
}

function createPane(application: ThemeApplication, positions: Map<string, number>) {
    const panel = element('section', '', 'tracking-pane');
    const heading = element('div', '', 'terminal-heading');
    const title = element('h2');
    const history = element('a', '', 'tracking-back');
    heading.append(title, history);
    const body = element('div', '', 'terminal-body');
    const form = element('form', '', 'catalog-filters');
    const search = element('input');
    search.type = 'search';
    search.maxLength = 256;
    const submit = element('button');
    submit.type = 'submit';
    const searchGroup = element('div', '', 'catalog-search');
    searchGroup.append(search, submit);
    const type = selectField(types),
        period = selectField(periods),
        sort = selectField(sorts);
    form.append(searchGroup, type.label, period.label, sort.label);
    const status = element('p', '', 'history-status');
    status.role = 'status';
    const scroll = element('div', '', 'terminal-scroll');
    scroll.role = 'region';
    scroll.tabIndex = 0;
    const icons = application.icons.observe(scroll, paintResourceIcon);
    const list = element('ul', '', 'history-list catalog-list');
    const help = element('p', '', 'catalog-help');
    const pages = element('nav', '', 'settings-actions');
    const next = element('a'),
        first = element('a');
    pages.append(first, next);
    const scope = element('strong', '', 'catalog-scope');
    scroll.append(scope, help, list, pages);
    body.append(form, status, scroll);
    panel.append(heading, body);
    let pageKey = '';
    let ready = false;
    let selected: string | undefined;
    let previousRange: number | undefined;
    let href: (options: TrackingCatalogLocation) => string;
    function remember() {
        if (!ready) return;
        positions.set(pageKey, scroll.scrollTop);
        if (positions.size > 40) positions.delete(positions.keys().next().value!);
        ready = false;
    }
    let route: CatalogRoute | undefined;
    let rows: Catalog['resources'] | Catalog['devices'] | undefined;
    let previousLocale: Translator | undefined;
    let withIcons = false;
    let targets: IconTarget[] = [];
    function navigate(changes: Partial<TrackingCatalogLocation>) {
        if (route)
            location.hash = href({
                ...route,
                search: search.value.trim(),
                after: null,
                ...changes
            });
    }
    form.onsubmit = (event) => {
        event.preventDefault();
        navigate({});
    };
    type.select.onchange = () => {
        const value = type.select.value as TrackingCatalogLocation['type'] | '';
        // Counts remain comparable when switching from one resource type to all types.
        navigate({
            type: value || null,
            ...(!value && route && catalogSortRequiresType(route.sort) ? { sort: 'INSERTS' } : {})
        });
    };
    sort.select.onchange = () => {
        const value = sort.select.value as TrackingCatalogLocation['sort'];
        navigate({ sort: value, ...(catalogSortRequiresType(value) && !route?.type ? { type: 'ITEM' } : {}) });
    };
    period.select.onchange = () =>
        navigate({
            minutes: Number(period.select.value) as TrackingCatalogLocation['minutes']
        });
    return {
        panel,
        remember,
        hide() {
            remember();
            panel.hidden = true;
            if (!route) return;
            icons.update([], null);
            targets = [];
            list.replaceChildren();
            rows = undefined;
            route = undefined;
        },
        render(
            state: ThemeState,
            locale: Translator,
            showIcons: boolean,
            current: CatalogRoute,
            catalog: Catalog,
            selection: string | undefined,
            navigateTo: typeof href,
            chartRange?: number
        ) {
            const compact = selection !== undefined;
            const key = trackingCatalogHref(current.gridKey, current);
            const nextKey = (compact ? 'compact' : 'full') + key;
            const changed = !route || nextKey !== pageKey || selection !== selected || previousRange !== chartRange;
            previousRange = chartRange;
            if (nextKey !== pageKey || catalog.status !== 'ready') remember();
            if (!route || nextKey !== pageKey) search.value = current.search;
            pageKey = nextKey;
            selected = selection;
            route = current;
            href = navigateTo;
            panel.hidden = false;
            panel.classList.toggle('catalog-compact', compact);
            heading.hidden = compact;
            help.hidden = compact;
            type.label.hidden = compact || current.devices;
            sort.label.hidden = period.label.hidden = compact;
            const scoped = current.devices || !!current.deviceId;
            title.textContent = locale.t(
                current.devices
                    ? current.resourceKey
                        ? 'trackingInitiators'
                        : 'trackingDevices'
                    : current.deviceId
                      ? 'trackingDeviceResources'
                      : 'trackingCatalogTitle'
            );
            history.hidden = !scoped;
            const root = trackingCatalogHref(current.gridKey, { archive: current.archive });
            const back = current.back;
            const valid = back && (back === root || back.startsWith(root + '?') || back.startsWith(root + '/'));
            history.textContent =
                '← ' + locale.t(current.deviceId && !back?.startsWith(root + '/') ? 'trackingDevices' : 'trackingTab');
            history.href = valid
                ? back
                : trackingCatalogHref(current.gridKey, {
                      archive: current.archive,
                      devices: !!current.deviceId,
                      minutes: current.minutes,
                      until: current.archive ? current.until : null
                  });
            scope.hidden = catalog.status !== 'ready' || (!current.resourceKey && !current.deviceId);
            scope.replaceChildren(
                renderMinecraftText(current.scopeLabel || current.resourceKey || current.deviceId || '')
            );

            form.classList.toggle('catalog-devices', current.devices);
            for (const option of sort.select.options) {
                option.hidden = current.devices
                    ? !isDeviceSort(option.value)
                    : option.value === 'OPERATIONS' || (!!current.deviceId && option.value === 'STOCK');
                option.disabled = option.hidden;
            }
            search.setAttribute(
                'aria-label',
                current.devices ? locale.t('trackingDeviceSearch') : locale.common('search')
            );
            search.placeholder = current.devices ? locale.t('trackingDeviceSearch') : locale.common('search');
            submit.textContent = locale.t('trackingSearchAction');
            type.render(locale.t('trackingType'), (value) =>
                value === ''
                    ? locale.common('all')
                    : locale.t({ ITEM: 'showItems', FLUID: 'showFluids', OTHER: 'trackingOther' }[value])
            );
            period.render(locale.t('trackingRange'), (value) => locale.duration(Number(value) * 60000));
            sort.render(locale.common('sort'), (value) => locale.t('trackingSort' + value));
            type.select.value = current.type || '';
            period.select.value = String(current.minutes);
            sort.select.value = current.sort;
            help.textContent = locale.t(
                current.devices
                    ? 'trackingDevicesIntro'
                    : current.deviceId
                      ? 'trackingDeviceIntro'
                      : 'trackingCatalogIntro'
            );
            if (current.until && !compact) {
                help.append(' ', locale.t('trackingUntil'), ' ', locale.dateTime(current.until));
                if (!current.archive) {
                    const live = element('a', locale.t('trackingLive'));
                    live.href = href({ ...current, after: null, until: null, back: null });
                    help.append(' ', live);
                }
            }
            scroll.setAttribute('aria-label', title.textContent);
            const data = current.devices ? catalog.devices : catalog.resources;
            status.textContent = catalog.error
                ? locale.common(catalog.error)
                : catalog.status !== 'ready'
                  ? locale.common('loading')
                  : !data.length
                    ? locale.t(current.devices ? 'trackingDevicesEmpty' : 'trackingCatalogEmpty')
                    : '';
            status.hidden = !status.textContent;
            if (changed || rows !== data || previousLocale !== locale || withIcons !== showIcons) {
                const numbers = new Intl.NumberFormat(state.preferences.language, { maximumFractionDigits: 3 });
                rows = data;
                targets = [];
                list.replaceChildren(
                    ...(current.devices
                        ? catalog.devices.map((device) =>
                              deviceRow(device, current, key, catalog.windowEnd, locale, numbers, compact)
                          )
                        : catalog.resources.map((resource) => {
                              const { row, link } = resourceRow(
                                  resource,
                                  catalog,
                                  current,
                                  locale,
                                  numbers,
                                  showIcons,
                                  compact,
                                  chartRange
                              );
                              if (showIcons && resource.icon) targets.push({ element: link, icon: resource.icon });
                              return row;
                          }))
                );
                if (compact) {
                    const index = current.devices
                        ? catalog.devices.findIndex((device) => device.deviceId === selection)
                        : catalog.resources.findIndex((resource) => resource.itemKey === selection);
                    list.children[index]?.firstElementChild?.setAttribute('aria-current', 'page');
                }
                previousLocale = locale;
                withIcons = showIcons;
            }
            icons.update(targets, catalog.icons);
            next.hidden = !catalog.nextAfter;
            next.textContent = locale.common('nextPage');
            next.href = href({
                ...current,
                after: catalog.nextAfter,
                until: catalog.windowEnd
            });
            first.hidden = !current.after;
            first.textContent = locale.t('trackingCatalogFirst');
            first.href = href({
                ...current,
                after: null,
                until: current.until
            });
            pages.hidden = next.hidden && first.hidden;
            if (!ready && catalog.status === 'ready') {
                const saved = positions.get(pageKey);
                scroll.scrollTop = saved ?? 0;
                if (compact && saved === undefined) {
                    const active = list.querySelector('[aria-current]');
                    if (active)
                        scroll.scrollTop =
                            active.getBoundingClientRect().top -
                            scroll.getBoundingClientRect().top -
                            scroll.clientHeight / 3;
                }
                ready = true;
            }
        },
        dispose: () => icons.dispose()
    };
}

export function createTrackingCatalogView(host: HTMLElement, application: ThemeApplication) {
    const panel = element('section', '', 'page-view tracking-catalog');
    const layout = element('div', '', 'tracking-layout');
    const tabs = element('nav', '', 'tracking-tabs');
    const resources = element('a');
    const devices = element('a');
    tabs.append(resources, devices);
    const positions = new Map<string, number>();
    const primary = createPane(application, positions);
    const parent = createPane(application, positions);
    const detailHost = element('div', '', 'terminal-scroll tracking-detail');
    layout.append(tabs, parent.panel, primary.panel, detailHost);
    panel.append(layout);
    host.append(panel);
    return {
        detailHost,
        render(state: ThemeState, locale: Translator, showIcons: boolean) {
            const route = state.route;
            if (route.view !== 'tracking') {
                primary.hide();
                parent.hide();
                panel.hidden = true;
                return;
            }
            panel.hidden = false;
            const { gridKey, archive } = route;
            const catalog = route.itemKey === null ? route : route.catalog;
            const device = route.itemKey === null && route.deviceId ? route : null;
            const showDevices = !!(catalog?.devices || catalog?.deviceId);
            const minutes = catalog?.minutes ?? trackingMinutes(state.resourceHistory.rangeMillis);
            const until = catalog ? catalog.until : state.resourceHistory.until;
            tabs.setAttribute('aria-label', locale.t('trackingTab'));
            resources.textContent = locale.t('trackingResources');
            devices.textContent = locale.t('trackingDevices');
            resources.setAttribute('aria-current', showDevices ? 'false' : 'page');
            devices.setAttribute('aria-current', showDevices ? 'page' : 'false');
            resources.href = trackingCatalogHref(
                gridKey,
                showDevices || !catalog ? { minutes, until, archive } : { ...catalog, archive }
            );
            const parentList = catalog?.deviceId
                ? parentDevices({ ...catalog, view: 'tracking', gridKey, itemKey: null })
                : undefined;
            devices.href = trackingCatalogHref(gridKey, {
                ...(parentList ??
                    (catalog?.devices ? catalog : { devices: true, minutes, until, back: location.hash })),
                archive
            });
            const split = !!catalog && (!!device || route.itemKey !== null);
            // Capture offsets while the previous layout still has its original row heights.
            if (layout.classList.contains('tracking-split') !== split) {
                primary.remember();
                parent.remember();
                layout.classList.toggle('tracking-split', split);
            }
            detailHost.hidden = route.itemKey === null;
            if (device && parentList) {
                parent.render(
                    state,
                    locale,
                    showIcons,
                    { ...parentList, view: 'tracking', gridKey, archive, itemKey: null },
                    state.trackingRelated,
                    device.deviceId!,
                    (options) =>
                        trackingCatalogHref(gridKey, {
                            ...device,
                            back: trackingCatalogHref(gridKey, { ...options, archive })
                        })
                );
            } else parent.hide();
            if (catalog) {
                primary.render(
                    state,
                    locale,
                    showIcons,
                    { ...catalog, view: 'tracking', gridKey, archive, itemKey: null },
                    state.trackingCatalog,
                    route.itemKey ?? undefined,
                    (options) =>
                        route.itemKey === null
                            ? trackingCatalogHref(gridKey, options)
                            : trackingHref(gridKey, route.itemKey, options, state.resourceHistory.rangeMillis, archive),
                    route.itemKey === null ? undefined : state.resourceHistory.rangeMillis
                );
            } else primary.hide();
        },
        dispose() {
            primary.dispose();
            parent.dispose();
        }
    };
}
