import type { ThemeApplication, ThemeState, Translator } from '../../app/theme-api.js';
import type { HistoricalResource, TrackingDevice, Unattributed } from '../../app/api-types.js';
import type { IconTarget } from '../../app/icons.js';
import { registryId } from '../../app/resource-helpers.js';
import { addonLabels } from '../../app/addon-types.js';
import {
    catalogSortRequiresType,
    parentDevices,
    periodEnding,
    trackingParent,
    isDeviceSort,
    trackingCatalogHref,
    trackingHref,
    type TrackingCatalogLocation
} from '../../app/router.js';
import { element } from './dom.js';
import { renderMinecraftText } from './minecraft-text.js';
import { createResourceIcon, paintResourceIcon } from './resource-icon.js';

type Catalog = ThemeState['trackingCatalog'];
type CatalogRoute = Extract<ThemeState['route'], { itemKey: null }>;
const sortGroups = {
    Stock: ['STOCK', 'STOCK_GAIN', 'STOCK_LOSS'],
    Flow: ['INPUT', 'OUTPUT', 'NET_GAIN', 'NET_LOSS'],
    Operations: ['OPERATIONS', 'INSERTS', 'EXTRACTS'],
    General: ['RECENT', 'NAME', 'NAME_DESC']
} as const satisfies Record<string, readonly CatalogRoute['sort'][]>;
const types = ['', 'ITEM', 'FLUID', 'OTHER'] as const;
const periods = ['15', '60', '1440'] as const;

function selectField() {
    const label = element('label');
    const caption = element('span');
    const select = element('select');
    label.append(caption, select);
    return { label, caption, select };
}

function renderSort(field: ReturnType<typeof selectField>, route: CatalogRoute, locale: Translator) {
    field.caption.textContent = locale.common('sort');
    const option = (value: CatalogRoute['sort']) => {
        const item = element('option', locale.t('trackingSort' + value));
        item.value = value;
        return item;
    };
    if (route.devices) {
        field.select.replaceChildren(...sortGroups.Operations.map(option));
        return;
    }
    field.select.replaceChildren();
    for (const [name, values] of Object.entries(sortGroups)) {
        if (route.deviceId && name === 'Stock') continue;
        const group = element('optgroup');
        group.label = locale.t('trackingGroup' + name);
        group.append(...values.map(option));
        field.select.append(group);
    }
}

function simpleSelect<T extends string>(values: readonly T[]) {
    const { label, caption, select } = selectField();
    const options = values.map((value) => {
        const option = element('option');
        option.value = value;
        select.append(option);
        return option;
    });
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
    route: Pick<CatalogRoute, 'gridKey' | 'archive' | 'minutes' | 'sort' | 'resourceKey'> & {
        scopeLabel?: string | null;
    },
    back: string,
    until: number | null,
    locale: Translator,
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
        sort: route.sort,
        originLabel: route.resourceKey ? (route.scopeLabel ?? undefined) : undefined,
        scopeLabel: [device.name, device.type, locationText].filter(Boolean).join(' · '),
        back
    });
    link.append(identity);
    row.append(link);
    link.append(deviceStats(device, locale, route.sort, !!route.resourceKey, compact));
    return row;
}

function deviceStats(totals: Unattributed, locale: Translator, sort: string, scoped: boolean, compact = false) {
    const stats = element('dl', '', 'catalog-stats');
    const metric = (key: string, value: bigint | null) => {
        if (compact && key !== sort) return;
        const group = element('div', '', sort === key ? 'catalog-ranked' : '');
        group.append(
            element('dt', locale.t('trackingTotal' + key)),
            element('dd', value === null ? '—' : locale.number(value))
        );
        stats.append(group);
    };
    const inserts = BigInt(totals.inputOperations),
        extracts = BigInt(totals.outputOperations);
    metric('OPERATIONS', inserts + extracts);
    metric('INSERTS', inserts);
    metric('EXTRACTS', extracts);
    if (scoped) {
        metric('INPUT', totals.input == null ? null : BigInt(totals.input));
        metric('OUTPUT', totals.output == null ? null : BigInt(totals.output));
    }
    return stats;
}

export function unattributedRow(totals: Unattributed, locale: Translator) {
    if (
        ![totals.input, totals.output, totals.inputOperations, totals.outputOperations].some(
            (v) => BigInt(v ?? 0) !== 0n
        )
    )
        return null;
    const row = element('li', '', 'catalog-unattributed');
    row.append(
        element('strong', locale.t('trackingUnattributed')),
        element('small', locale.t('trackingUnattributedHelp')),
        deviceStats(totals, locale, '', totals.input != null || totals.output != null)
    );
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
    chartRange?: number,
    originKey?: string | null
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
    if (resource.addonType) identity.append(element('small', resource.addonType.label || resource.addonType.id));
    product.append(identity);
    link.append(product);
    row.append(link);
    const isOrigin = originKey === key;
    if (isOrigin) {
        row.classList.add('catalog-origin');
        identity.append(element('small', locale.t('trackingOrigin')));
    }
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
    if (!route.deviceId && (!compact || route.sort === 'STOCK')) {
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
    const net = route.sort === 'NET_GAIN' || route.sort === 'NET_LOSS';
    const change = route.sort === 'STOCK_GAIN' || route.sort === 'STOCK_LOSS';
    if (net || change) {
        const delta = catalog.stock[key]?.change;
        const value = net
            ? totals
                ? BigInt(totals.input) - BigInt(totals.output)
                : null
            : delta == null
              ? null
              : BigInt(delta);
        add(
            locale.t(net ? 'trackingNetPeriod' : 'trackingStockChange'),
            value === null ? '—' : (value > 0n ? '+' : '') + numbers.format(value),
            locale.t(net ? 'trackingNetHelp' : 'trackingStockChangeHelp'),
            true
        );
    }
    const operations = isDeviceSort(route.sort);
    const rate = (sort: string, count: bigint | null) => {
        if (compact && sort !== route.sort) return;
        const value = count === null ? '—' : perMinute(count, route.minutes, numbers);
        const detail =
            count === null
                ? locale.t('trackingNoFlowSample')
                : locale.t('trackingWindowTotal', { total: numbers.format(count) });
        add(locale.t('trackingMetric' + sort), value, detail, sort === route.sort);
    };
    if (route.sort === 'OPERATIONS' || (operations && !route.deviceId))
        rate('OPERATIONS', totals ? BigInt(totals.inputOperations) + BigInt(totals.outputOperations) : null);
    if (!operations || route.deviceId) {
        rate('INPUT', totals ? BigInt(totals.input) : null);
        rate('OUTPUT', totals ? BigInt(totals.output) : null);
    }
    if (operations) {
        rate('INSERTS', totals ? BigInt(totals.inputOperations) : null);
        rate('EXTRACTS', totals ? BigInt(totals.outputOperations) : null);
    }
    if (stats.childElementCount) link.append(stats);
    if (route.sort === 'RECENT' && catalog.lastObservedAt[key] != null) {
        link.append(
            element(
                'small',
                locale.t('trackingLastSeen', { time: locale.dateTime(catalog.lastObservedAt[key]) }),
                'catalog-last-seen'
            )
        );
    }
    if (!compact && !route.deviceId) {
        const devices = element('a', locale.t('trackingInitiators'), 'catalog-initiators');
        devices.setAttribute('aria-description', resource.displayName);
        devices.href = trackingCatalogHref(route.gridKey, {
            archive: route.archive,
            devices: true,
            resourceKey: key,
            scopeLabel: resource.displayName,
            minutes: route.minutes,
            until: catalog.windowEnd ?? route.until,
            back: location.hash
        });
        row.append(devices);
    }
    return { row, link };
}

function catalogTitle(current: CatalogRoute, locale: Translator) {
    return locale.t(
        current.devices ? 'trackingDevices' : current.deviceId ? 'trackingDeviceResources' : 'trackingCatalogTitle'
    );
}

function createPane(application: ThemeApplication, positions: Map<string, number>) {
    const panel = element('section', '', 'tracking-pane');
    const body = element('div', '', 'terminal-body');
    const form = element('form', '', 'catalog-filters');
    const search = element('input');
    search.type = 'search';
    search.maxLength = 256;
    const submit = element('button');
    submit.type = 'submit';
    const searchGroup = element('div', '', 'catalog-search');
    searchGroup.append(search, submit);
    const type = simpleSelect(types),
        period = simpleSelect(periods),
        sort = selectField();
    const addons = element('optgroup');
    let previousTypes: Catalog['addonTypes'] | undefined;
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
    const origin = element('a', '', 'catalog-origin-link');
    const extra = element('ul', '', 'history-list catalog-list');
    scroll.append(scope, origin, help, list, pages, extra);
    body.append(form, status, scroll);
    panel.append(body);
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
        const selected = type.select.value;
        const addonType = selected.startsWith('addon:') ? selected.slice(6) : null;
        const value = addonType ? 'OTHER' : types.find((type) => type === selected);
        // Counts remain comparable when switching from one resource type to all types.
        navigate({
            type: value || null,
            addonType,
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
    function message(state: ThemeState, current: CatalogRoute, catalog: Catalog, locale: Translator, empty: boolean) {
        if (catalog.error) return [locale.common(catalog.error)];
        if (catalog.status !== 'ready') return [locale.common('loading')];
        const action = (key: string, click: () => void) => {
            const button = element('button', locale.t(key));
            button.type = 'button';
            button.onclick = click;
            return button;
        };
        const notice: (string | HTMLElement)[] = [];
        const grid =
            !current.archive && state.gridStatus === 'ready'
                ? state.grids.find((grid) => grid.key === current.gridKey)
                : undefined;
        const device = current.devices || !!current.deviceId;
        const disabled = device
            ? grid?.isFlowTracked === false || grid?.deviceFlowTracked === false
            : grid?.isStorageTracked === false && grid?.isFlowTracked === false;
        const disabledLabel = locale.t(device ? 'trackingDeviceOff' : 'trackingOff');
        if (!empty) return disabled && !period.label.hidden ? [disabledLabel] : [];
        const typeName = type.select.selectedOptions[0].text.toLocaleLowerCase(state.preferences.language);
        const noDevices = current.devices && catalog.hasDeviceHistory === false;
        if (!disabled && noDevices) notice.push(locale.t('trackingNoDevices'));
        else if (current.search || (current.type && !disabled)) {
            const label = current.type
                ? current.search
                    ? 'trackingNoTypeMatches'
                    : 'trackingNoType'
                : 'trackingNoMatches';
            notice.push(locale.t(label, { type: typeName, search: current.search }));
        } else if (!disabled) {
            notice.push(
                locale.t(
                    current.devices
                        ? 'trackingDevicesEmpty'
                        : current.deviceId
                          ? 'trackingEmptyPeriod'
                          : current.until || current.archive
                            ? 'trackingNoObservations'
                            : 'trackingNoRecords'
                )
            );
        }
        const allTypes = {
            type: null,
            addonType: null,
            sort: catalogSortRequiresType(current.sort) ? ('INSERTS' as const) : current.sort
        };
        if (current.type && (!disabled || current.search))
            notice.push(action('trackingAllTypes', () => navigate(allTypes)));
        if (current.search) notice.push(action('trackingClearFilters', () => navigate({ ...allTypes, search: '' })));
        if (disabled) {
            const settings = element('a', locale.common('networkSettingsLink'));
            settings.href = '#/grids/' + encodeURIComponent(current.gridKey) + '/settings';
            notice.push(element('span', disabledLabel), settings);
        } else if (device && !noDevices && !current.search && !period.label.hidden) {
            notice.push(action('trackingChangePeriod', () => period.select.focus()));
        }
        return notice;
    }
    let previousNotice = '';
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
            help.hidden = false;
            type.label.hidden = compact || current.devices;
            sort.label.hidden = period.label.hidden = compact;
            const originKey = current.deviceId ? parentDevices(current).resourceKey : null;
            const label = current.deviceId ? current.originLabel : current.scopeLabel;
            origin.hidden =
                compact ||
                !originKey ||
                catalog.status !== 'ready' ||
                catalog.resources.some((resource) => resource.itemKey === originKey);
            if (!origin.hidden && originKey) {
                origin.replaceChildren(locale.t('trackingOrigin') + ' · ', renderMinecraftText(label || originKey));
                origin.href = trackingHref(current.gridKey, originKey, current);
            }
            scope.hidden = catalog.status !== 'ready' || (!current.resourceKey && !current.deviceId);
            scope.replaceChildren(
                renderMinecraftText(current.scopeLabel || current.resourceKey || current.deviceId || '')
            );

            form.classList.toggle('catalog-devices', current.devices);
            search.setAttribute(
                'aria-label',
                current.devices ? locale.t('trackingDeviceSearch') : locale.common('search')
            );
            search.placeholder = current.devices
                ? locale.t(compact ? 'trackingShortSearch' : 'trackingDeviceSearch')
                : locale.common('search');
            submit.textContent = locale.t('trackingSearchAction');
            type.render(locale.t('trackingType'), (value) =>
                value === ''
                    ? locale.common('all')
                    : locale.t({ ITEM: 'showItems', FLUID: 'showFluids', OTHER: 'trackingOther' }[value])
            );
            period.render(locale.t('trackingRange'), (value) => locale.duration(Number(value) * 60000));
            if (changed || previousLocale !== locale) renderSort(sort, current, locale);
            if (previousTypes !== catalog.addonTypes || changed || previousLocale !== locale) {
                previousTypes = catalog.addonTypes;
                const labels = addonLabels(catalog.addonTypes);
                if (current.addonType && !labels.has(current.addonType))
                    labels.set(current.addonType, current.addonType);
                addons.label = locale.t('addonTypes');
                addons.replaceChildren(...Array.from(labels, ([id, label]) => new Option(label, 'addon:' + id)));
                if (labels.size) type.select.append(addons);
                else addons.remove();
            }
            type.select.value = current.addonType ? 'addon:' + current.addonType : current.type || '';
            period.select.value = String(current.minutes);
            sort.select.value = current.sort;
            help.textContent = compact
                ? [locale.t('trackingSort' + current.sort), locale.duration(current.minutes * 60000)].join(' · ')
                : locale.t(
                      current.devices
                          ? 'trackingDevicesIntro'
                          : current.deviceId
                            ? 'trackingDeviceIntro'
                            : 'trackingCatalogIntro'
                  );
            if (!compact && (current.sort === 'NET_GAIN' || current.sort === 'NET_LOSS'))
                help.append(' ', locale.t('trackingNetHelp'));
            if (!compact && (current.sort === 'STOCK_GAIN' || current.sort === 'STOCK_LOSS'))
                help.append(' ', locale.t('trackingStockChangeHelp'));
            scroll.setAttribute('aria-label', catalogTitle(current, locale));
            const data = current.devices ? catalog.devices : catalog.resources;
            const notice = message(state, current, catalog, locale, !data.length);
            const noticeKey = notice.map((part) => (typeof part === 'string' ? part : part.textContent)).join();
            if (changed || previousNotice !== noticeKey) {
                previousNotice = noticeKey;
                status.replaceChildren(...notice);
                status.hidden = !notice.length;
            }
            if (changed || rows !== data || previousLocale !== locale || withIcons !== showIcons) {
                const numbers = new Intl.NumberFormat(state.preferences.language, { maximumFractionDigits: 3 });
                rows = data;
                targets = [];
                const missing =
                    current.devices &&
                    !compact &&
                    catalog.unattributed &&
                    unattributedRow(catalog.unattributed, locale);
                extra.hidden = !missing;
                extra.replaceChildren(...(missing ? [missing] : []));
                list.replaceChildren(
                    ...(current.devices
                        ? catalog.devices.map((device) =>
                              deviceRow(device, current, key, catalog.windowEnd, locale, compact)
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
                                  chartRange,
                                  originKey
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

function periodControl() {
    const form = element('form', '', 'tracking-clock');
    const end = element('time');
    const change = element('button');
    change.type = 'button';
    const input = element('input');
    input.type = 'datetime-local';
    input.required = true;
    input.min = '1970-01-01T00:00';
    const apply = element('button');
    const live = element('a');
    form.append(end, change, input, apply, live);
    let at: number | null = null;
    let lastAddress = '';
    function edit(active: boolean) {
        apply.hidden = input.hidden = !active;
        change.setAttribute('aria-expanded', String(active));
        if (active) {
            const timestamp = at ?? Date.now();
            const local = new Date(timestamp - new Date(timestamp).getTimezoneOffset() * 60000);
            input.value = local.toISOString().slice(0, 16);
            input.focus();
        }
    }
    change.onclick = () => edit(!!input.hidden);
    input.onkeydown = (e) => {
        if (e.key === 'Escape') {
            edit(false);
            change.focus();
        }
    };
    return {
        form,
        render(route: Extract<ThemeState['route'], { view: 'tracking' }>, range: number, locale: Translator) {
            at = route.until;
            end.hidden = at === null;
            if (at !== null) {
                end.dateTime = new Date(at).toISOString();
                end.textContent = locale.t('trackingUntil') + ' ' + locale.dateTime(at);
            }
            if (lastAddress !== location.hash) {
                edit(false);
                lastAddress = location.hash;
            }
            change.textContent = locale.t('trackingChangeEnd');
            input.setAttribute('aria-label', locale.t('trackingUntil'));
            apply.textContent = locale.t('trackingApply');
            live.hidden = !!route.archive || at === null;
            live.textContent = locale.t('trackingLive');
            if (!live.hidden) live.href = periodEnding(route, null, range);
            form.onsubmit = (e) => {
                e.preventDefault();
                const time = new Date(input.value).getTime();
                if (Number.isFinite(time) && time > 0) {
                    location.hash = periodEnding(route, time, range);
                    edit(false);
                    change.focus();
                }
            };
        }
    };
}

export function createTrackingCatalogView(host: HTMLElement, application: ThemeApplication) {
    const panel = element('section', '', 'page-view tracking-catalog');
    const layout = element('div', '', 'terminal-body tracking-layout');
    const title = element('h2');
    const history = element('a', '', 'tracking-back');
    const refreshed = element('small', '', 'catalog-refreshed');
    const positions = new Map<string, number>();
    const primary = createPane(application, positions);
    const parent = createPane(application, positions);
    const detailHost = element('div', '', 'terminal-scroll tracking-detail');
    const controls = element('div', '', 'terminal-heading tracking-controls');
    const clock = periodControl();
    const toggle = element('button', '', 'catalog-toggle');
    toggle.type = 'button';
    const expand = (open: boolean) => {
        layout.classList.toggle('catalog-expanded', open);
        toggle.setAttribute('aria-expanded', String(open));
    };
    let lastSelection: string | undefined;
    toggle.onclick = () => expand(!layout.classList.contains('catalog-expanded'));
    controls.append(title, refreshed, history, clock.form, toggle);
    layout.append(parent.panel, primary.panel, detailHost);
    panel.append(controls, layout);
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
            const parentList = device ? parentDevices(device) : null;
            title.textContent = route.itemKey === null ? catalogTitle(route, locale) : locale.common('resourceHistory');
            const updated = state.trackingCatalog.refreshedAt;
            refreshed.hidden = route.itemKey !== null || !updated;
            if (updated) refreshed.textContent = locale.common('updated', { time: locale.time(updated) });
            history.hidden = route.itemKey !== null || (!route.deviceId && !route.devices);
            if (route.itemKey === null && !history.hidden) {
                const source = trackingParent(route);
                const label = route.deviceId ? route.originLabel : route.scopeLabel;
                history.replaceChildren(
                    '← ',
                    source?.itemKey && label
                        ? renderMinecraftText(label)
                        : locale.t(route.deviceId && !source?.itemKey ? 'trackingDevices' : 'trackingResources')
                );
                history.href = source
                    ? periodEnding(source, route.until)
                    : trackingCatalogHref(gridKey, {
                          archive,
                          devices: !!route.deviceId,
                          minutes: route.minutes,
                          until: route.until
                      });
            }
            clock.render(
                route,
                route.itemKey === null
                    ? route.minutes * 60000
                    : (route.chartRange ?? state.resourceHistory.rangeMillis),
                locale
            );
            const split = !!catalog && (!!device || route.itemKey !== null);
            toggle.hidden = !split;
            toggle.textContent = locale.t(device ? 'trackingChangeDevice' : 'trackingChangeResource');
            const selection = device ? 'device:' + device.deviceId : (route.itemKey ?? undefined);
            if (lastSelection !== selection) expand(false);
            lastSelection = selection;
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
