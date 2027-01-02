import type { ThemeApplication, ThemeState } from '../../app/theme-api.js';
import type { Translator } from '../../app/i18n.js';
import type { IconTarget } from '../../app/icons.js';
import { inlineResourceName, paintResourceIcon } from './resource-icon.js';

type Status = ThemeState['networkStatus'];

export function createNetworkStatusView(application: ThemeApplication) {
    const panel = document.createElement('section');
    panel.className = 'network-status';
    const heading = document.createElement('h3');
    const message = document.createElement('p');
    message.role = 'status';
    const metrics = document.createElement('dl');
    const list = document.createElement('div');
    list.className = 'network-machines inset-frame';
    list.role = 'region';
    list.tabIndex = 0;
    const table = document.createElement('table');
    list.append(table);
    panel.append(heading, metrics, message, list);
    const icons = application.icons.observe(list, paintResourceIcon);
    let previous: Status['data'] = null;
    let previousLocale: Translator | undefined;
    let hasIcons = false;

    function metric(label: string, value: string) {
        const group = document.createElement('div');
        const term = document.createElement('dt');
        term.textContent = label;
        const detail = document.createElement('dd');
        detail.textContent = value;
        group.append(term, detail);
        metrics.append(group);
    }

    return {
        panel,
        dispose: () => icons.dispose(),
        render({ data, loading, error, icons: metadata }: Status, locale: Translator, available: boolean) {
            const { common: t, number } = locale;
            panel.hidden = !available && !data && !loading && !error;
            heading.textContent = t('networkStatus');
            list.setAttribute('aria-label', t('networkMachines'));
            message.textContent = '';
            if (data) {
                if (data.truncated) message.textContent = t('networkPartial');
                else if (!data.machines.length) message.textContent = t('networkEmpty');
            } else message.textContent = t(error || (loading ? 'loading' : 'networkRefresh'));
            message.hidden = !message.textContent;
            message.classList.toggle('api-error', !!error);
            if (hasIcons && !metadata) icons.update([], null);
            hasIcons = !!metadata;
            if (previous === data && previousLocale === locale) return;
            previous = data;
            previousLocale = locale;
            metrics.hidden = !data;
            metrics.replaceChildren();
            list.hidden = !data?.machines.length;
            table.replaceChildren();
            if (!data) return;
            const language = application.state.preferences.language;
            const measurements = new Intl.NumberFormat(language, { maximumSignificantDigits: 10 });
            function measure(value: number | null, unit = '') {
                return value === null ? t('networkUnknown') : measurements.format(value) + unit;
            }
            metric(t('networkEnergy'), data.infiniteEnergy ? t('networkInfinite') : measure(data.storedEnergy, ' AE'));
            metric(t('networkInput'), measure(data.averageInput, ' AE/t'));
            metric(t('networkNodes'), number(data.nodeCount));
            metric(t('networkCapacity'), data.infiniteEnergy ? t('networkInfinite') : measure(data.maxEnergy, ' AE'));
            metric(t('networkUsage'), measure(data.averageUsage, ' AE/t'));
            metric(
                t('networkChannels'),
                data.channelsEnabled ? measure(data.channelsUsed) : t('networkChannelsDisabled')
            );
            const header = table.createTHead().insertRow();
            for (const title of ['networkMachine', 'networkMachineCount', 'networkIdle']) {
                const cell = document.createElement('th');
                cell.scope = 'col';
                cell.textContent = t(title);
                header.append(cell);
            }
            const body = table.createTBody();
            const targets: IconTarget[] = [];
            const names = new Intl.Collator(language);
            const machines = [...data.machines].sort(
                (a, b) =>
                    Number(b.missingChannel) - Number(a.missingChannel) ||
                    b.count - a.count ||
                    names.compare(a.resource.displayName, b.resource.displayName)
            );
            for (const machine of machines) {
                const row = body.insertRow();
                const cell = row.insertCell();
                const name = inlineResourceName(machine.resource.displayName);
                cell.append(name);
                if (metadata) targets.push({ element: name, icon: machine.resource.icon });
                if (data.channelsEnabled && machine.missingChannel !== false) {
                    const warning = document.createElement('small');
                    warning.className = machine.missingChannel ? 'api-error' : 'hint';
                    warning.textContent = t(machine.missingChannel ? 'networkMissing' : 'networkMissingUnknown');
                    cell.append(warning);
                }
                row.insertCell().textContent = number(machine.count);
                row.insertCell().textContent = measure(machine.idlePower, ' AE/t');
            }
            if (metadata) icons.update(targets, metadata);
        }
    };
}
