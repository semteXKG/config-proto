'use strict';

/*
 * Datenbrowser. Liest über /browser/…, schreibt über die normale Client-API /configs.
 * Routen: #/schemas, #/new, #/configs/<id> (folgt der neuesten Revision), #/configs/<id>/<revision>
 *
 * Werte kommen aus fremden Dokumenten und landen deshalb nur als Text im DOM, nie als HTML.
 */

const POLL_MS = 2500;
const nav = document.getElementById('nav');
const main = document.getElementById('main');

let schemas = [];
let rows = [];
let configs = [];
let page = null; // { nodes, refresh() } der aktuellen Seite

function h(tag, props, ...children) {
    const el = document.createElement(tag);
    for (const [key, value] of Object.entries(props || {})) {
        if (value === undefined || value === null || value === false) continue;
        if (key.startsWith('on')) el.addEventListener(key.slice(2), value);
        else if (key === 'value') el.value = value;
        else el.setAttribute(key, value === true ? '' : value);
    }
    el.append(...children.flat().filter(c => c !== null && c !== undefined && c !== false));
    return el;
}

async function getJson(url) {
    const response = await fetch(url);
    if (!response.ok) throw Object.assign(new Error(`${url}: HTTP ${response.status}`), { status: response.status });
    return response.json();
}

// ---------- Schemas ----------

/** Felder, die auseinander hervorgehen (gleicher Name oder replaces), stehen in einer gemeinsamen Zeile. */
function buildRows() {
    const groups = [];
    for (const schema of schemas) {
        for (const field of schema.fields) {
            const related = groups.filter(g => g.names.has(field.name) || field.replaces.some(r => g.names.has(r)));
            const group = related[0] || { names: new Set(), versions: {} };
            if (!related.length) groups.push(group);
            for (const other of related.slice(1)) {
                other.names.forEach(n => group.names.add(n));
                for (const [v, fields] of Object.entries(other.versions)) {
                    group.versions[v] = [...(group.versions[v] || []), ...fields];
                }
                groups.splice(groups.indexOf(other), 1);
            }
            group.names.add(field.name);
            (group.versions[schema.version] ||= []).push(field);
        }
    }
    return groups;
}

function typeLabel(type) {
    switch (type.kind) {
        case 'enum': return type.values.join(' | ');
        case 'array': return `[${typeLabel(type.element)}]`;
        case 'object': return `{ ${type.fields.map(f => `${f.name}${f.required ? '' : '?'}: ${typeLabel(f.type)}`).join(', ')} }`;
        default: return type.kind;
    }
}

function sample(type, name) {
    switch (type.kind) {
        case 'int': return 1;
        case 'enum': return type.values[0];
        case 'array': return [];
        case 'object': return Object.fromEntries(type.fields.map(f => [f.name, sample(f.type, f.name)]));
        default: return name;
    }
}

/** Versionen als Spalten, verwandte Felder als Zeilen. cell(field, schema) liefert den Inhalt je Feld. */
function matrix(cell, changedFields = new Set()) {
    return h('div', { class: 'scroll', tabindex: 0, role: 'region', 'aria-label': 'Versionen im Vergleich' },
        h('table', {},
            h('thead', {}, h('tr', {}, schemas.map(s => h('th', { scope: 'col' }, `v${s.version}`,
                h('small', {}, [s.status, s.major && 'Major', s.latest && 'neueste, wird gespeichert']
                    .filter(Boolean).join(' · ')))))),
            h('tbody', {}, rows.map(row => h('tr', { class: [...row.names].some(n => changedFields.has(n)) && 'changed' },
                schemas.map(s => h('td', {}, row.versions[s.version]
                    ? row.versions[s.version].map(f => h('div', { class: 'field' }, cell(f, s)))
                    : h('span', { class: 'note' }, `in v${s.version} nicht sichtbar`))))))));
}

function schemaCell(field, schema) {
    const note = (text, warn) => h('span', { class: warn ? 'note warn' : 'note' }, text);
    const out = [
        h('b', {}, field.name), field.required ? ' (Pflicht)' : '',
        h('span', { class: 'value' }, typeLabel(field.type)),
    ];
    if (field.default !== undefined) out.push(note(`Default: ${JSON.stringify(field.default)}`));
    if (!field.creatableFromOlder) out.push(note('Anlegen aus älteren Versionen nicht möglich', true));
    if (!field.enumOverwritableFromOlder) out.push(note('Neue Werte sind vor älteren Clients geschützt'));

    const isNew = field.since === schema.version && schema !== schemas[0];
    if (isNew) {
        if (field.replaces.length) out.push(note(`Ersetzt ${field.replaces.join(', ')}`));
        if (field.derived) out.push(note(`Berechnet: ${field.derived}`));
        if (field.down === 'LOSSY') out.push(note(`Für ältere Versionen mit Verlust: ${field.downRule}`, true));
    }
    const mapping = (title, map) => map && note(`${title}: ${Object.entries(map).map(([a, b]) => `${a} → ${b}`).join(', ')}`);
    out.push(mapping('Für ältere Versionen', field.enumDownMapping), mapping('Aus älteren Versionen', field.enumUpMapping));
    if (field.ownMigration) out.push(note('Migration: eigener Code'));
    else if (isNew) out.push(note('Migration: aus der Deklaration abgeleitet'));
    return out;
}

function showSchemas() {
    return {
        nodes: [
            h('h1', {}, 'Schemas'),
            h('p', { class: 'muted' }, 'Jede Zeile zeigt, was aus einem Feld über die Versionen geworden ist.'),
            matrix(schemaCell),
        ],
        refresh() {},
    };
}

// ---------- Configs ----------

function valueText(value) {
    if (Array.isArray(value) && value.length) return value.map(v => JSON.stringify(v)).join('\n');
    return JSON.stringify(value);
}

function valueCell(revision) {
    const views = Object.fromEntries(revision.views.map(v => [v.version, v]));
    return (field, schema) => {
        const view = views[schema.version];
        const value = view.document[field.name];
        return [
            h('b', {}, field.name),
            value === undefined
                ? h('span', { class: 'note' }, 'nicht gesetzt')
                : h('span', { class: 'value' }, valueText(value)),
            view.defaults.includes(field.name) && h('span', { class: 'note' }, 'Default, nicht gespeichert'),
            view.incomplete.includes(field.name) && h('span', { class: 'note warn' },
                `v${schema.version} sieht nicht den ganzen gespeicherten Wert`),
        ];
    };
}

function changeLine(change) {
    return h('span', { class: 'value' }, `${change.path}: `,
        'from' in change && h('del', {}, JSON.stringify(change.from)),
        'from' in change && 'to' in change && ' → ',
        'to' in change ? h('ins', {}, JSON.stringify(change.to)) : ' gelöscht');
}

function historyList(id, revisions, selected) {
    return h('ol', { class: 'history' }, revisions.map(r => h('li', {},
        h('a', { href: r === revisions[0] ? `#/configs/${id}` : `#/configs/${id}/${r.number}`,
                'aria-current': r === selected && 'true' },
            h('span', {}, h('b', {}, `Revision ${r.number}`),
                h('span', { class: 'note' }, `über v${r.writtenBy}, ${new Date(r.writtenAt).toLocaleTimeString('de')}`)),
            h('span', {}, r.changes ? r.changes.map(changeLine)
                : h('span', { class: 'muted' }, r.number === 1 ? 'Angelegt' : 'Ältere Revisionen sind nicht mehr vorhanden'))))));
}

async function showConfig(id, number) {
    let detail = await getJson(`/browser/configs/${encodeURIComponent(id)}`);
    const title = h('h1', {});
    const overview = h('div', {});
    const form = writeForm(id, () => detail.revisions, () => poll());

    function render() {
        const selected = number ? detail.revisions.find(r => r.number === number) : detail.revisions[0];
        const focused = overview.contains(document.activeElement) && document.activeElement.getAttribute('href');
        const scrolled = overview.querySelector('.history')?.scrollTop || 0;
        title.textContent = detail.revisions[0].stored.name || id;
        overview.replaceChildren(
            h('p', { class: 'muted' }, id),
            h('h2', {}, 'Verlauf'),
            historyList(id, detail.revisions, selected),
            h('h2', {}, number ? `Revision ${number}, wie jede Version sie sieht` : 'Aktueller Stand, wie jede Version ihn sieht'),
            selected
                ? matrix(valueCell(selected), new Set((selected.changes || []).map(c => c.path.split(/[.[]/)[0])))
                : h('p', {}, `Revision ${number} ist nicht mehr in der Historie. `, h('a', { href: `#/configs/${id}` }, 'Zur aktuellen')),
            selected?.changes?.length ? h('p', { class: 'note' }, `Hervorgehoben: in Revision ${selected.number} geändert.`) : null);
        overview.querySelector('.history').scrollTop = scrolled;
        if (focused) overview.querySelector(`a[href="${CSS.escape(focused)}"]`)?.focus();
    }

    render();
    return {
        nodes: [title, overview, h('h2', {}, 'Ändern'), form.element],
        async refresh() {
            const current = configs.find(c => c.id === id);
            if (current && current.revision === detail.revisions[0].number) return;
            detail = await getJson(`/browser/configs/${encodeURIComponent(id)}`);
            render();
            form.refresh();
        },
    };
}

// ---------- Schreiben ----------

function versionSelect(selected) {
    return h('select', {}, schemas.map(s => h('option', { value: s.version, selected: s.version === selected },
        `v${s.version}${s.status === 'SUPPORTED' ? '' : ` (${s.status})`}`)));
}

async function send(method, url, version, body, ifMatch) {
    const headers = {
        'Config-Schema-Version': version,
        'Content-Type': method === 'PATCH' ? 'application/merge-patch+json' : 'application/json',
    };
    if (ifMatch) headers['If-Match'] = `"${ifMatch}"`;
    const response = await fetch(url, { method, headers, body });
    const text = await response.text();
    let json = null;
    try { json = text ? JSON.parse(text) : null; } catch { /* kein JSON: nur der Status zählt */ }
    return { response, json };
}

function resultMessage({ response, json }) {
    const revision = (response.headers.get('ETag') || '').replaceAll('"', '');
    if (response.ok) {
        const resolved = response.headers.get('Config-Conflicts-Resolved');
        return [h('b', { class: 'ok' }, response.headers.get('Config-Write') === 'no-op'
            ? 'Nichts geändert, keine neue Revision' : `Gespeichert als Revision ${revision}`),
            resolved && h('span', { class: 'note warn' }, `Konflikt aufgelöst mit ${resolved}`)];
    }
    const details = [
        ...(json?.violations || []).map(v => `${v.path || 'Dokument'}: ${v.message}`),
        ...(json?.conflicts || []).map(c => `${c.path}: gespeichert ist ${JSON.stringify(c.stored)}, `
            + `erwartet war ${JSON.stringify(c.from)}, gewollt ${JSON.stringify(c.to)}`),
    ];
    return [h('b', { class: 'error' }, `Abgelehnt (${response.status})`),
        details.length ? h('ul', {}, details.map(d => h('li', {}, d))) : h('div', {}, json?.message || json?.error || '')];
}

/** Gemeinsamer Rahmen: Eingabe, Hinweis, Absenden, Ergebnis. */
function editor(controls, hint, buttonText, submit) {
    const body = h('textarea', { spellcheck: 'false', 'aria-label': 'JSON' });
    const result = h('div', { class: 'result', role: 'status' });
    const button = h('button', { class: 'primary' }, buttonText);
    const element = h('form', {
        async onsubmit(event) {
            event.preventDefault();
            try {
                JSON.parse(body.value);
            } catch (e) {
                result.replaceChildren(h('b', { class: 'error' }, 'Kein gültiges JSON'), h('div', {}, e.message));
                return;
            }
            button.disabled = true;
            try {
                const answer = await submit(body.value);
                result.replaceChildren(...resultMessage(answer).filter(Boolean));
            } catch {
                result.replaceChildren(h('b', { class: 'error' }, 'Der Server ist nicht erreichbar'));
            } finally {
                button.disabled = false;
            }
        },
    }, h('div', { class: 'row' }, controls), hint, body, button, result);
    return { element, body, result };
}

function writeForm(id, revisions, onSaved) {
    const version = versionSelect(schemas[0].version);
    const method = h('select', {}, h('option', { value: 'PUT' }, 'Ganzes Objekt (PUT)'),
        h('option', { value: 'PATCH' }, 'Nur Änderungen (PATCH)'));
    const ifMatch = h('select', {});
    const hint = h('p', { class: 'muted' });
    let prefilled = '';

    const form = editor([
        h('label', {}, 'Als Client in Version', version),
        h('label', {}, 'Art', method),
        h('label', {}, 'Gelesener Stand (If-Match)', ifMatch),
    ], hint, 'Speichern', async text => {
        const answer = await send(method.value, `/configs/${encodeURIComponent(id)}`, version.value, text, ifMatch.value);
        if (answer.response.ok) {
            prefilled = form.body.value; // gespeicherte Eingabe darf durch den neuen Stand ersetzt werden
            ifMatch.value = '';
            await onSaved();
            fill();
        }
        return answer;
    });

    function fill() {
        const list = revisions();
        const base = list.find(r => String(r.number) === ifMatch.value) || list[0];
        const view = base.views.find(v => String(v.version) === version.value);
        prefilled = method.value === 'PATCH' ? '{}' : JSON.stringify(view.document, null, 2);
        form.body.value = prefilled;
        hint.textContent = method.value === 'PATCH'
            ? 'Nur die genannten Felder ändern sich. null löscht ein optionales Feld.'
            : 'Weggelassene Felder bleiben unverändert. null löscht ein optionales Feld.';
    }

    function refresh() {
        const keep = ifMatch.value;
        ifMatch.replaceChildren(h('option', { value: '' }, 'Nicht angeben'),
            ...revisions().map(r => h('option', { value: r.number }, `Revision ${r.number}`)));
        ifMatch.value = revisions().some(r => String(r.number) === keep) ? keep : '';
        if (form.body.value === prefilled) fill(); // eigene Eingaben nie überschreiben
    }

    for (const control of [version, method, ifMatch]) {
        control.addEventListener('change', () => { fill(); form.result.replaceChildren(); });
    }
    refresh();
    return { element: form.element, refresh };
}

function showNew() {
    const version = versionSelect(schemas.at(-1).version);
    const form = editor([h('label', {}, 'Als Client in Version', version)],
        h('p', { class: 'muted' }, 'Weggelassene optionale Felder werden nicht gespeichert. Hat ein Feld einen Default, erscheint er beim Lesen.'),
        'Anlegen', async text => {
            const answer = await send('POST', '/configs', version.value, text);
            if (answer.response.ok) {
                await loadConfigs();
                location.hash = `#${answer.response.headers.get('Location')}`;
            }
            return answer;
        });
    const fill = () => {
        const schema = schemas.find(s => String(s.version) === version.value);
        form.body.value = JSON.stringify(
            Object.fromEntries(schema.fields.map(f => [f.name, sample(f.type, f.name)])), null, 2);
        form.result.replaceChildren();
    };
    version.addEventListener('change', fill);
    fill();
    return { nodes: [h('h1', {}, 'Neue Config'), form.element], refresh() {} };
}

// ---------- Navigation ----------

function route() {
    const [area, id, revision] = location.hash.replace(/^#\/?/, '').split('/').map(decodeURIComponent);
    return { area: area || 'schemas', id, revision: Number(revision) || null };
}

function renderNav() {
    const { area, id } = route();
    const link = (href, current, ...content) => h('a', { href, 'aria-current': current && 'page' }, content);
    const focused = nav.contains(document.activeElement) && document.activeElement.getAttribute('href');
    nav.replaceChildren(
        h('strong', {}, 'Datenbrowser'),
        link('#/schemas', area === 'schemas', h('span', {}, 'Schemas')),
        h('span', { class: 'label' }, configs.length ? 'Configs' : 'Noch keine Configs'),
        ...configs.map(c => link(`#/configs/${c.id}`, area === 'configs' && id === c.id,
            h('span', { title: c.id }, c.name || c.id), h('span', { class: 'rev' }, `Rev. ${c.revision}`))),
        link('#/new', area === 'new', h('span', {}, 'Neue Config')));
    if (focused) nav.querySelector(`a[href="${CSS.escape(focused)}"]`)?.focus();
}

async function loadConfigs() {
    const next = await getJson('/browser/configs');
    if (JSON.stringify(next) === JSON.stringify(configs)) return;
    configs = next;
    renderNav();
}

let navigation = 0;

async function navigate() {
    const ticket = ++navigation;
    const { area, id, revision } = route();
    renderNav();
    try {
        const next = area === 'configs' && id ? await showConfig(id, revision) : area === 'new' ? showNew() : showSchemas();
        if (ticket !== navigation) return; // inzwischen wurde eine andere Seite geöffnet
        page = next;
        main.replaceChildren(...next.nodes);
    } catch (e) {
        if (ticket !== navigation) return;
        page = null;
        main.replaceChildren(h('h1', {}, e.status === 404 ? `${id} gibt es nicht` : 'Laden fehlgeschlagen'),
            h('p', {}, e.status === 404
                ? 'Die Daten liegen nur im Speicher und sind nach einem Neustart der App weg.' : e.message));
    }
}

function offline(isOffline) {
    const banner = document.getElementById('offline');
    if (isOffline && !banner) {
        document.body.append(h('p', { id: 'offline', class: 'banner', role: 'alert' },
            'Die App antwortet nicht. Die Anzeige ist nicht aktuell.'));
    } else if (!isOffline && banner) {
        banner.remove();
    }
}

async function poll() {
    try {
        if (document.getElementById('offline')) {
            // Nach einem Neustart können Schemas und Daten andere sein.
            schemas = await getJson('/browser/schemas');
            rows = buildRows();
            offline(false);
            await loadConfigs();
            await navigate();
            return;
        }
        await loadConfigs();
        await page?.refresh();
    } catch (e) {
        if (e.status === 404) await navigate();
        else offline(true);
    }
}

async function start() {
    try {
        schemas = await getJson('/browser/schemas');
        rows = buildRows();
        await loadConfigs();
    } catch (e) {
        main.replaceChildren(h('h1', {}, 'Laden fehlgeschlagen'), h('p', {}, e.message));
        return;
    }
    window.addEventListener('hashchange', navigate);
    await navigate();
    setInterval(poll, POLL_MS);
}

start();
