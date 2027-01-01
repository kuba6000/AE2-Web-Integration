import type { ThemeState, Translator } from '../../app/theme-api.js';
import { archiveHref } from '../../app/router.js';
import { element } from './dom.js';

type Statistics = NonNullable<ThemeState['database']['data']>;
type Row = Statistics['tables'][number];
const columns = ['name', 'rows', 'dataBytes', 'indexBytes', 'total'] as const;
type Column = (typeof columns)[number];
const labels: Record<Column, string> = {
    name: 'databaseTable',
    rows: 'databaseCount',
    dataBytes: 'databaseData',
    indexBytes: 'databaseIndexes',
    total: 'databaseTotal'
};

function amount(row: Row, column: Exclude<Column, 'name'>) {
    if (column !== 'total') return row[column];
    return row.dataBytes === null || row.indexBytes === null ? null : row.dataBytes + row.indexBytes;
}

function tableView(data: Statistics, locale: Translator) {
    const t = locale.common;
    const table = element('table', '', 'database-tables');
    const header = table.createTHead().insertRow();
    const body = table.createTBody();
    const sizes = data.tables.some((row) => row.dataBytes !== null);
    let sort: Column = sizes ? 'total' : 'rows';
    let descending = true;
    function sortRows() {
        for (const [index, cell] of Array.from(header.cells).entries()) {
            if (columns[index] === sort) cell.setAttribute('aria-sort', descending ? 'descending' : 'ascending');
            else cell.removeAttribute('aria-sort');
        }
        const sorted = [...data.tables].sort((a, b) => {
            const names = a.name.localeCompare(b.name);
            if (sort === 'name') return descending ? -names : names;
            const left = amount(a, sort);
            const right = amount(b, sort);
            if (left === null || right === null) return Number(left === null) - Number(right === null) || names;
            return (descending ? right - left : left - right) || names;
        });
        body.replaceChildren(
            ...sorted.map((row) => {
                const line = element('tr');
                const name = element('th', row.name);
                name.scope = 'row';
                line.append(name);
                for (const column of columns) {
                    if (column === 'name') continue;
                    const value = amount(row, column);
                    const cell = line.insertCell();
                    if (value === null) {
                        cell.textContent = t('databaseUnavailable');
                        cell.className = 'unavailable';
                    } else if (column === 'rows') cell.textContent = locale.number(value);
                    else {
                        cell.textContent = locale.bytes(value);
                        cell.title = locale.number(value) + ' B';
                    }
                }
                return line;
            })
        );
    }
    for (const column of columns) {
        const cell = element('th');
        cell.scope = 'col';
        const button = element('button', t(labels[column]));
        button.disabled = !sizes && column !== 'name' && column !== 'rows';
        button.onclick = () => {
            descending = column === sort ? !descending : column !== 'name';
            sort = column;
            sortRows();
        };
        cell.append(button);
        header.append(cell);
    }
    sortRows();
    return table;
}

function details(data: Statistics, locale: Translator) {
    const t = locale.common;
    const summary = element('dl', '', 'database-summary');
    function metric(label: string, value: string) {
        const pair = element('div');
        pair.append(element('dt', label), element('dd', value));
        summary.append(pair);
    }
    metric(t('databaseSize'), locale.bytes(data.databaseBytes));
    metric(t('databaseFree'), locale.bytes(data.freeBytes));
    metric(t('databaseWal'), data.walBytes === null ? t('databaseUnavailable') : locale.bytes(data.walBytes));
    metric(t('databaseRows'), locale.number(data.tables.reduce((total, row) => total + row.rows, 0)));
    metric('SQLite', data.sqliteVersion);
    metric(t('databaseSchema'), locale.number(data.schemaVersion));

    const path = element('p', '', 'database-path');
    path.append(element('span', t('databasePath')), element('code', data.path ?? t('databaseUnavailable')));
    const hint = element('p', '', 'hint');
    const archive = element('a', t('archive'));
    archive.href = archiveHref();
    hint.append(t('databaseBrowse') + ' ', archive, '. ' + t('databaseOpen'));
    const table = tableView(data, locale);
    const content = [summary, path, hint];
    if (data.tables.every((row) => row.dataBytes === null))
        content.push(element('p', t('databaseMissingSizes'), 'hint'));
    const scroll = element('div', '', 'database-table-scroll');
    scroll.append(table);
    return [...content, scroll];
}

export function createDatabaseView(host: HTMLElement) {
    const panel = element('section', '', 'database-view page-view');
    const heading = element('div', '', 'terminal-heading');
    const title = element('h2');
    title.id = 'database-title';
    panel.setAttribute('aria-labelledby', title.id);
    const status = element('p', '', 'hint');
    status.role = 'status';
    heading.append(title, status);
    const body = element('div', '', 'terminal-scroll database-body');
    panel.append(heading, body);
    host.append(panel);
    let displayed: Statistics | null = null;
    let language: string | undefined;
    function render(state: ThemeState, locale: Translator) {
        panel.hidden = state.route.view !== 'database';
        const { data, error, loading } = state.database;
        if (panel.hidden && !displayed) return;
        title.textContent = locale.common('database');
        status.textContent = loading ? locale.common('loading') : error ? locale.common(error) : '';
        status.classList.toggle('api-error', !!error);
        if (data === displayed && language === state.preferences.language) return;
        language = state.preferences.language;
        displayed = data;
        body.replaceChildren(...(data ? details(data, locale) : []));
    }
    return { render };
}
