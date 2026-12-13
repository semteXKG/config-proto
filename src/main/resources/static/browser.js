'use strict';

/*
 * Datenbrowser. Liest über /browser/…, schreibt über die normale Client-API /configs.
 * Routen: #/schemas/<schema>, #/schemas/<schema>/new (neue Version), #/new-schema, #/new (neue Config),
 *         #/configs/<id> (folgt der neuesten Revision), #/configs/<id>/<revision>
 *
 * Werte kommen aus fremden Dokumenten und landen deshalb nur als Text im DOM, nie als HTML.
 */

const POLL_MS = 2500;
const nav = document.getElementById('nav');
const main = document.getElementById('main');

let schemas = []; // { id, versions, rows }, nach ID sortiert
let schemasJson = '';
let configs = [];
let page = null; // { nodes, refresh(), dirty() } der aktuellen Seite; dirty: es gibt ungespeicherte Eingaben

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

const schemaById = id => schemas.find(s => s.id === id);

/** Felder, die auseinander hervorgehen (gleicher Name oder replaces), stehen in einer gemeinsamen Zeile. */
function buildRows(versions) {
    const groups = [];
    for (const version of versions) {
        for (const field of version.fields) {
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
            (group.versions[version.version] ||= []).push(field);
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

/** Was einer Version noch bevorsteht, z.B. „nur Lesen ab 1.3.2027“. Ist sie schon GONE, steht das im Status. */
function schedule(version) {
    const day = instant => new Date(instant).toLocaleDateString('de');
    return [
        version.status === 'SUPPORTED' && version.deprecation && `veraltet ab ${day(version.deprecation)}`,
        ['SUPPORTED', 'DEPRECATED'].includes(version.status) && version.readOnlyFrom && `nur Lesen ab ${day(version.readOnlyFrom)}`,
        version.status !== 'GONE' && version.sunset && `Ende am ${day(version.sunset)}`,
    ].filter(Boolean).join(', ');
}

/** Versionen als Spalten, verwandte Felder als Zeilen. cell(field, version) liefert den Inhalt je Feld. */
function matrix(schema, cell, { changedFields = new Set(), definitionLinks = false } = {}) {
    return h('div', { class: 'scroll', tabindex: 0, role: 'region', 'aria-label': 'Versionen im Vergleich' },
        h('table', {},
            h('thead', {}, h('tr', {}, schema.versions.map(s => h('th', { scope: 'col' }, `v${s.version}`,
                h('small', {}, [s.status, s.major && 'Major', s.latest && 'neueste, wird gespeichert']
                    .filter(Boolean).join(' · ')),
                schedule(s) && h('small', {}, schedule(s)),
                definitionLinks && h('small', {}, h('a', { href: `/schemas/${schema.id}/versions/${s.version}` }, 'JSON')))))),
            h('tbody', {}, schema.rows.map(row => h('tr', { class: [...row.names].some(n => changedFields.has(n)) && 'changed' },
                schema.versions.map(s => h('td', {}, row.versions[s.version]
                    ? row.versions[s.version].map(f => h('div', { class: 'field' }, cell(f, s)))
                    : h('span', { class: 'note' }, `in v${s.version} nicht sichtbar`))))))));
}

function schemaCell(field, version, isFirst) {
    const note = (text, warn) => h('span', { class: warn ? 'note warn' : 'note' }, text);
    const out = [
        h('b', {}, field.name), field.required ? ' (Pflicht)' : '',
        h('span', { class: 'value' }, typeLabel(field.type)),
    ];
    if (field.default !== undefined) out.push(note(`Default: ${JSON.stringify(field.default)}`));
    if (!field.creatableFromOlder) out.push(note('Anlegen aus älteren Versionen nicht möglich', true));
    if (!field.enumOverwritableFromOlder) out.push(note('Neue Werte sind vor älteren Clients geschützt'));

    const isNew = field.since === version.version && !isFirst;
    if (isNew) {
        if (field.replaces.length) out.push(note(`Ersetzt ${field.replaces.join(', ')}`));
        if (field.derived) out.push(note(`Berechnet: ${field.derived}`));
        if (field.downPattern) out.push(note(`Zerlegt mit: ${field.downPattern}`));
    }
    const steps = [...field.migrationUp, ...field.migrationDown];
    if (field.down === 'LOSSY' && (isNew || steps.length)) {
        out.push(note(['Für ältere Versionen mit Verlust', field.downRule].filter(Boolean).join(': '), true));
    }
    if (steps.length) {
        out.push(note(`Umrechnung hierher: ${field.migrationUp.join('; ')}`),
            field.migrationDown.length ? note(`Umrechnung zurück: ${field.migrationDown.join('; ')}`) : null);
    }
    const mapping = (title, map) => map && note(`${title}: ${Object.entries(map).map(([a, b]) => `${a} → ${b}`).join(', ')}`);
    out.push(mapping('Für ältere Versionen', field.enumDownMapping), mapping('Aus älteren Versionen', field.enumUpMapping));
    if (field.unknownToOlder.length) {
        out.push(note(`Für ältere Versionen UNKNOWN_MIGRATION: ${field.unknownToOlder.join(', ')}`, true));
    }
    if (steps.length) return out;
    if (field.ownMigration) out.push(note('Migration: eigener Code'));
    else if (isNew) out.push(note('Migration: aus der Deklaration abgeleitet'));
    return out;
}

function showSchema(id) {
    const schema = schemaById(id);
    if (!schema) {
        return {
            nodes: [h('h1', {}, id ? `Schema ${id} gibt es nicht` : 'Noch keine Schemas'),
                h('p', {}, h('a', { href: '#/new-schema' }, 'Neues Schema anlegen'))],
            refresh() {},
            dirty: () => false,
        };
    }
    return {
        nodes: [
            h('h1', {}, `Schema ${id}`),
            h('p', { class: 'muted' }, 'Jede Zeile zeigt, was aus einem Feld über die Versionen geworden ist.'),
            matrix(schema, (f, v) => schemaCell(f, v, v === schema.versions[0]), { definitionLinks: true }),
            h('p', {}, h('a', { href: `#/schemas/${id}/new` }, 'Neue Version anlegen')),
        ],
        refresh() {},
        dirty: () => false,
    };
}

/** Antwort von POST /schemas/preview. */
function previewResult({ version, accepted, configs }) {
    const changeText = c => `${c.path}: ${c.from === undefined ? 'fehlt' : JSON.stringify(c.from)} → `
        + `${c.to === undefined ? 'fehlt' : JSON.stringify(c.to)}`;
    const configBlock = config => [
        h('h3', {}, config.id),
        config.problems.length
            ? [h('b', { class: 'error' }, 'Verhindert das Anlegen'),
                h('ul', {}, config.problems.map(p => h('li', {}, `${p.path}: ${p.message}`)))]
            : null,
        h('div', { class: 'scroll' }, h('table', {},
            h('tr', {}, h('th', {}, `Bisher (v${version - 1})`), h('th', {}, `Danach (v${version})`)),
            h('tr', {}, [config.before, config.after].map(doc => h('td', {}, doc
                ? h('code', { class: 'document' }, JSON.stringify(doc, null, 2)) : 'nicht umrechenbar'))))),
        config.olderVersions.map(old => old.error
            ? h('span', { class: 'note warn' }, `v${old.version} kann die Config nicht mehr lesen: ${old.error.path}: ${old.error.message}`)
            : old.changes.length
                ? h('span', { class: 'note warn' }, `v${old.version} sieht danach anders: ${old.changes.map(changeText).join('; ')}`)
                : h('span', { class: 'note' }, `v${old.version} sieht dasselbe wie bisher`)),
        config.lostRevisions.length
            ? h('span', { class: 'note warn' }, `Aus dem Verlauf fallen die Revisionen ${config.lostRevisions.join(', ')}`) : null,
    ];
    return [
        h('b', { class: accepted ? 'ok' : 'error' }, accepted
            ? 'Vorschau: ließe sich so anlegen. Es wurde nichts gespeichert.'
            : 'Vorschau: würde abgelehnt. Es wurde nichts gespeichert.'),
        ...(configs.length ? configs.flatMap(configBlock).flat() : [h('div', {}, 'Es gibt noch keine Configs dieses Schemas.')]),
    ];
}

/** Neue Version von schema, ohne schema ein ganz neues. */
function showNewSchema(schema) {
    const version = schema ? schema.versions.at(-1).version + 1 : 1;
    const initial = JSON.stringify(schema
        ? { id: schema.id, version, fields: [{ name: 'neuesFeld', type: 'string', default: 'Wert' }] }
        : { id: 'mein-schema', version, fields: [{ name: 'name', type: 'string', required: true }] }, null, 2);
    const hints = schema
        ? ['Nur nennen, was sich ändert. Alle anderen Felder bleiben, wie sie sind.',
            `Gespeicherte Configs dieses Schemas werden sofort auf v${version} gehoben. Die Version landet als `
            + `${schema.id}/v${version}.json im Schema-Ordner und lässt sich danach nicht mehr ändern.`,
            'Mit retire legt sie fest, wann ältere Versionen enden: '
            + `"retire": { "olderThan": ${version}, "readOnlyFrom": "2030-01-01T00:00:00Z", "goneFrom": "2030-03-01T00:00:00Z" }`]
        : ['Die id ist der eindeutige Name des Schemas: Kleinbuchstaben, Ziffern und Bindestriche. Sie bleibt für immer.',
            'Das Schema landet als <id>/v1.json im Schema-Ordner. Version 1 lässt sich danach nicht mehr ändern.'];
    const post = (url, text) => request(url, {
        method: 'POST', headers: { 'Content-Type': 'application/json' }, body: text,
    });
    const form = editor([], h('div', {}, hints.map(hint => h('p', { class: 'muted' }, hint))),
        schema ? `Version ${version} anlegen` : 'Schema anlegen', async text => {
            const answer = await post('/schemas', text);
            if (answer.response.ok) {
                await loadSchemas();
                form.body.value = initial;
                location.hash = `#/schemas/${answer.json.id}`;
            }
            return answer;
        }, text => post('/schemas/preview', text), previewResult);
    form.body.value = initial;
    return {
        nodes: [h('h1', {}, schema ? `Schema ${schema.id}: neue Version` : 'Neues Schema'), form.element],
        refresh() {},
        dirty: () => form.body.value !== initial,
    };
}

// ---------- Configs ----------

function valueText(value) {
    if (Array.isArray(value) && value.length) return value.map(v => JSON.stringify(v)).join('\n');
    return JSON.stringify(value);
}

function valueCell(revision) {
    const views = Object.fromEntries(revision.views.map(v => [v.version, v]));
    return (field, version) => {
        const view = views[version.version];
        if (!view) return h('span', { class: 'note' }, 'wird geladen'); // Version kam nach dem Laden der Config dazu
        if (view.error) return [h('b', {}, field.name), h('span', { class: 'note warn' }, 'nicht lesbar')];
        const value = view.document[field.name];
        return [
            h('b', {}, field.name),
            value === undefined
                ? h('span', { class: 'note' }, 'nicht gesetzt')
                : h('span', { class: 'value' }, valueText(value)),
            view.defaults.includes(field.name) && h('span', { class: 'note' }, 'Default, nicht gespeichert'),
            view.incomplete.includes(field.name) && h('span', { class: 'note warn' },
                `v${version.version} sieht nicht den ganzen gespeicherten Wert`),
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
    if (!schemaById(detail.schema)) await loadSchemas(); // Schema kam eben erst dazu
    const title = h('h1', {});
    const overview = h('div', {});
    const form = writeForm(id, schemaById(detail.schema), () => detail.revisions, () => poll());

    function render() {
        const selected = number ? detail.revisions.find(r => r.number === number) : detail.revisions[0];
        const focused = overview.contains(document.activeElement) && document.activeElement.getAttribute('href');
        const scrolled = overview.querySelector('.history')?.scrollTop || 0;
        title.textContent = detail.revisions[0].stored.name || id;
        overview.replaceChildren(
            h('p', { class: 'muted' }, `${id} · Schema `, h('a', { href: `#/schemas/${detail.schema}` }, detail.schema)),
            h('h2', {}, 'Verlauf'),
            historyList(id, detail.revisions, selected),
            h('h2', {}, number ? `Revision ${number}, wie jede Version sie sieht` : 'Aktueller Stand, wie jede Version ihn sieht'),
            selected
                ? matrix(schemaById(detail.schema), valueCell(selected), { changedFields: new Set((selected.changes || []).map(c => c.path.split(/[.[]/)[0])) })
                : h('p', {}, `Revision ${number} ist nicht mehr in der Historie. `, h('a', { href: `#/configs/${id}` }, 'Zur aktuellen')),
            ...(selected?.views || []).filter(v => v.error).map(v =>
                h('p', { class: 'note warn' }, `v${v.version} kann diesen Stand nicht lesen: ${v.error}`)),
            selected?.changes?.length ? h('p', { class: 'note' }, `Hervorgehoben: in Revision ${selected.number} geändert.`) : null);
        overview.querySelector('.history').scrollTop = scrolled;
        if (focused) overview.querySelector(`a[href="${CSS.escape(focused)}"]`)?.focus();
    }

    render();
    return {
        nodes: [title, overview, h('h2', {}, 'Ändern'), form.element],
        dirty: form.dirty,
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

function versionOptions(schema, selected) {
    return schema.versions.map(v => h('option', { value: v.version, selected: v === selected },
        `v${v.version}${v.status === 'SUPPORTED' ? '' : ` (${v.status})`}`));
}

async function send(method, url, schema, version, body, ifMatch) {
    const headers = {
        'Config-Schema': schema,
        'Config-Schema-Version': version,
        'Content-Type': method === 'PATCH' ? 'application/merge-patch+json' : 'application/json',
    };
    if (ifMatch) headers['If-Match'] = `"${ifMatch}"`;
    return request(url, { method, headers, body });
}

async function request(url, options) {
    const response = await fetch(url, options);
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
        ...(json?.errors || []),
        ...(json?.violations || []).map(v => `${v.path || 'Dokument'}: ${v.message}`),
        ...(json?.conflicts || []).map(c => `${c.path}: gespeichert ist ${JSON.stringify(c.stored)}, `
            + `erwartet war ${JSON.stringify(c.from)}, gewollt ${JSON.stringify(c.to)}`),
    ];
    return [h('b', { class: 'error' }, `Abgelehnt (${response.status})`),
        details.length ? h('ul', {}, details.map(d => h('li', {}, d))) : h('div', {}, json?.message || json?.error || '')];
}

/**
 * Gemeinsamer Rahmen: Eingabe, Hinweis, Absenden, Ergebnis.
 * preview(text) ist ein zweiter Knopf, der nichts speichert; show(json) stellt sein Ergebnis dar.
 */
function editor(controls, hint, buttonText, submit, preview, show) {
    const body = h('textarea', { spellcheck: 'false', 'aria-label': 'JSON' });
    const result = h('div', { class: 'result', role: 'status' });
    const button = h('button', { class: 'primary' }, buttonText);
    const previewButton = preview && h('button', {}, 'Vorschau');
    const element = h('form', {
        async onsubmit(event) {
            event.preventDefault();
            try {
                JSON.parse(body.value);
            } catch (e) {
                result.replaceChildren(h('b', { class: 'error' }, 'Kein gültiges JSON'), h('div', {}, e.message));
                return;
            }
            const onlyPreview = previewButton && event.submitter === previewButton;
            button.disabled = true;
            try {
                const answer = await (onlyPreview ? preview : submit)(body.value);
                result.replaceChildren(...(onlyPreview && answer.response.ok
                    ? show(answer.json) : resultMessage(answer)).filter(Boolean));
            } catch {
                result.replaceChildren(h('b', { class: 'error' }, 'Der Server ist nicht erreichbar'));
            } finally {
                button.disabled = false;
            }
        },
    }, h('div', { class: 'row' }, controls), hint, body, h('div', { class: 'buttons' }, previewButton, button), result);
    return { element, body, result };
}

function writeForm(id, schema, revisions, onSaved) {
    const writable = schema.versions.find(v => v.status === 'SUPPORTED' || v.status === 'DEPRECATED');
    const version = h('select', {}, versionOptions(schema, writable));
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
        const answer = await send(method.value, `/configs/${encodeURIComponent(id)}`, schema.id, version.value, text,
            ifMatch.value);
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
    return { element: form.element, refresh, dirty: () => form.body.value !== prefilled };
}

function showNew() {
    if (!schemas.length) return showSchema();
    const schema = h('select', {}, schemas.map(s => h('option', { value: s.id }, s.id)));
    const version = h('select', {});
    const form = editor([h('label', {}, 'Schema', schema), h('label', {}, 'Als Client in Version', version)],
        h('p', { class: 'muted' }, 'Weggelassene optionale Felder werden nicht gespeichert. Hat ein Feld einen Default, erscheint er beim Lesen.'),
        'Anlegen', async text => {
            const answer = await send('POST', '/configs', schema.value, version.value, text);
            if (answer.response.ok) {
                await loadConfigs();
                location.hash = `#${answer.response.headers.get('Location')}`;
            }
            return answer;
        });
    let prefilled = '';
    const fill = () => {
        const selected = schemaById(schema.value).versions.find(v => String(v.version) === version.value);
        prefilled = JSON.stringify(
            Object.fromEntries(selected.fields.map(f => [f.name, sample(f.type, f.name)])), null, 2);
        form.body.value = prefilled;
        form.result.replaceChildren();
    };
    const fillVersions = () => {
        const selected = schemaById(schema.value);
        version.replaceChildren(...versionOptions(selected, selected.versions.at(-1)));
        fill();
    };
    schema.addEventListener('change', fillVersions);
    version.addEventListener('change', fill);
    fillVersions();
    return {
        nodes: [h('h1', {}, 'Neue Config'), form.element],
        refresh() {},
        dirty: () => form.body.value !== prefilled,
    };
}

// ---------- Navigation ----------

function route() {
    const [area, id, detail] = location.hash.replace(/^#\/?/, '').split('/').map(decodeURIComponent);
    if (!area || area === 'schemas') return { area: 'schemas', id: id || schemas[0]?.id, isNew: detail === 'new' };
    return { area, id, revision: Number(detail) || null };
}

function renderNav() {
    const { area, id } = route();
    const link = (href, current, ...content) => h('a', { href, 'aria-current': current && 'page' }, content);
    const focused = nav.contains(document.activeElement) && document.activeElement.getAttribute('href');
    nav.replaceChildren(...[
        h('strong', {}, 'Datenbrowser'),
        h('span', { class: 'label' }, 'Schemas'),
        ...schemas.map(s => link(`#/schemas/${s.id}`, area === 'schemas' && id === s.id,
            h('span', { title: s.id }, s.id), h('span', { class: 'rev' }, `v${s.versions.at(-1).version}`))),
        link('#/new-schema', area === 'new-schema', h('span', {}, 'Neues Schema')),
        h('span', { class: 'label' }, configs.length ? 'Configs' : 'Noch keine Configs'),
        link('#/new', area === 'new', h('span', {}, 'Neue Config')),
        ...schemas.map(s => [s, configs.filter(c => c.schema === s.id)]).filter(([, own]) => own.length)
            .flatMap(([s, own]) => [h('span', { class: 'label' }, s.id),
                ...own.map(c => link(`#/configs/${c.id}`, area === 'configs' && id === c.id,
                    h('span', { title: c.id }, c.name || c.id), h('span', { class: 'rev' }, `Rev. ${c.revision}`)))]),
    ]);
    if (focused) nav.querySelector(`a[href="${CSS.escape(focused)}"]`)?.focus();
}

/** Lädt die Schemas und meldet, ob sie sich geändert haben. */
async function loadSchemas() {
    const next = await getJson('/browser/schemas');
    const json = JSON.stringify(next);
    if (json === schemasJson) return false;
    schemasJson = json;
    schemas = next.map(s => ({ ...s, rows: buildRows(s.versions) }));
    renderNav();
    return true;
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
    const { area, id, revision, isNew } = route();
    renderNav();
    try {
        const next = area === 'configs' && id ? await showConfig(id, revision)
            : area === 'new' ? showNew()
            : area === 'new-schema' ? showNewSchema()
            : isNew && schemaById(id) ? showNewSchema(schemaById(id)) : showSchema(id);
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

let schemasChanged = false;

async function poll() {
    try {
        if (document.getElementById('offline')) {
            // Nach einem Neustart können Schemas und Daten andere sein.
            await loadSchemas();
            offline(false);
            await loadConfigs();
            await navigate();
            return;
        }
        schemasChanged = await loadSchemas() || schemasChanged;
        await loadConfigs();
        if (schemasChanged && !page?.dirty()) {
            // Neu aufbauen, damit die neue Version überall auftaucht; eigene Eingaben gehen aber vor.
            schemasChanged = false;
            await navigate();
        } else {
            await page?.refresh();
        }
    } catch (e) {
        if (e.status === 404) await navigate();
        else offline(true);
    }
}

async function start() {
    try {
        await loadSchemas();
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
