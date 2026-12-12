# Config Schema Diff – Prototyp-Spezifikation

## Ziel

Prototyp einer Config-Verwaltung für versionierte JSON-Configs, bei der Clients mit **alten Schema-Versionen weiter lesen und schreiben können, ohne dass Felder verloren gehen**, die sie nicht kennen.

Stack: **Java 21, Spring Boot 3, Jackson, Gradle, JUnit 5 (+ jqwik für Property-Tests).**
Umfang: **Kern-Engine + REST-API.** Persistenz nur in-memory (mit Revisionshistorie für ETags).

## Ausgangsproblem

- Configs sind JSON und haben ein versioniertes Schema (Pflicht-/optionale Felder, Enums, verschachtelte Objekte).
- Jede Schema-Änderung erhöht die Version. Neue Felder können Migrationen haben, z.B. „wenn nicht gesetzt, aus anderen Feldern berechnen“.
- Lesen liefert bisher immer die neueste Version, Schreiben akzeptiert eine Version, gespeichert wird in der neuesten.
- Probleme: alte Clients brechen beim Lesen; ein alter Client, der ein Objekt ohne ein ihm unbekanntes Feld zurückschreibt, löscht dieses Feld für alle.

## Kernprinzipien

1. **Gespeichert wird immer in der neuesten Version N.**
2. **Gelesen wird in der Version K des Clients**: `down(stored, K)`.
3. **Geschrieben wird als Diff, nie als Replace** (Algorithmus unten).
4. **Migrationen sind Lenses**: jede hat `up` und `down`, ist rein (keine Zufallswerte, keine Zeitstempel, kein I/O) und nach Release unveränderlich.
5. **Nie still Daten verlieren**: was nicht darstellbar ist, wird mit einem Fehler abgelehnt.

## Schreib-Algorithmus

```
Eingabe: stored (vN, kann fehlen bei Create), w (vK), optional If-Match-Revision

rev    = If-Match ? revision(If-Match) : stored      // echte Basis, falls vorhanden
base   = down(rev, K)                                // bei Create: {}
base'  = normalize(base, K); w' = normalize(w, K)    // Defaults, null vs. absent
upBase = up(base', K→N)
upW    = up(w', K→N)
delta  = diff(upBase, upW)
if delta leer → No-op: keine neue Revision, 200 mit aktuellem Stand
result, conflicts = apply(delta, stored, policy)
fidelity(result, base', w', K)                       // 422 bei Abweichung
validate(result, N)                                  // 422, Pfade nach vK zurückgemappt
save(result) → neue Revision, ETag
```

### Diff-Regeln
- Objekte: rekursiv über die Vereinigung der Keys.
- Arrays, deren Elemente alle ein `id`-Feld haben: Diff pro Element über die ID (Pfadsegment `[id=x]`).
- Arrays ohne IDs: atomar als Ganzes.
- Op = `{path, op: set|del, from, to}`.

### Konflikte
Pro Op: ist `stored[path]` weder `from` noch `to`, ist es ein Konflikt.
Policy (konfigurierbar): `REJECT` (409, Default), `STORED_WINS`, `CLIENT_WINS`.
`stored[path] == to` ist idempotent und kein Konflikt.

### Normalisierung (wichtig)
Viele Client-Serializer lassen null, leere Arrays oder Default-Werte weg (`omitempty`, `NON_NULL`).
Vor dem Diff werden `base` und `w` in vK normalisiert: vK-Defaults anwenden, absent und null laut Schema gleich behandeln.
Weglassen eines Felds bedeutet **nicht** Löschen; Löschen geht nur über explizites `null` bei optionalen Feldern.

### Fidelity-Check
```
changed = paths(diff(base', w'))
echo    = normalize(down(result, K), K)
für jeden p in changed: echo[p] != w'[p] → 422 "Änderung an <p> ist in vN nicht darstellbar"
```
Fängt Writes ab, die nichts bewirken, anders ankommen als gemeint, oder durch verlustbehaftete Lenses Nachbarwerte zerstören.

## Schema-Modell

Jede Version deklariert ihre Felder. Ein neues Feld muss seine Kompatibilitätseigenschaften deklarieren:

```yaml
field: timeoutMs
since: 2
presence: optional | required
default: none | static(5000) | derived(<rule>)
materializeDefault: false
down: drop | map(<rule>) | lossy
creatableFromOlder: true | false
```

Für den Prototyp reicht es, Schemas und Migrationen als Java-Code zu definieren (Registry beim Start).
Die Deklarationen sollen trotzdem als Daten vorliegen, damit die Engine sie prüfen kann.

### Prüfregeln beim Start (später CI)
- `required` ohne `static`/`derived` Default → nur erlaubt mit `creatableFromOlder: false`, sonst Startfehler.
- `derived` → `down` muss `drop` sein (sonst propagieren Änderungen der Quellfelder nie).
- `down: lossy` → Version muss als Major markiert sein.
- Enum-Erweiterung → `down` braucht ein Mapping für jeden neuen Wert.

## REST-API

| Methode | Pfad | Verhalten |
|---|---|---|
| `GET` | `/configs/{id}` | Liefert `down(stored, K)`. Header `ETag: "<revision>"`. |
| `POST` | `/configs` | Create in vK. Body in vK, gespeichert in vN. 201 + `Location` + `ETag`. |
| `PUT` | `/configs/{id}` | Ganzes Objekt in vK, wird per Diff angewendet (Algorithmus oben). Optional `If-Match`. |
| `PATCH` | `/configs/{id}` | JSON Merge Patch (RFC 7396) in vK. Wird intern auf `down(stored,K)` angewendet und dann wie PUT behandelt. |
| `GET` | `/schemas` | Unterstützte Versionen mit Status. |

Version des Clients: Header `Config-Schema-Version: <K>`. Fehlt er → neueste Version.

Antwortcodes:
- `200/201` Erfolg, `200` auch bei No-op (Header `Config-Write: no-op`)
- `409` Konflikt (Body: Liste der Konflikte mit Pfad, from, to, gespeicherter Wert)
- `412` If-Match passt nicht (Revision existiert nicht mehr in der Historie)
- `422` Validierung oder Fidelity-Check fehlgeschlagen (Pfade in vK)
- `410` Version außerhalb des Support-Fensters bzw. im Status read-only bei Writes

Versionsstatus: `SUPPORTED → DEPRECATED → READ_ONLY → GONE`.
Bei `DEPRECATED` Header `Deprecation` und `Sunset` mitschicken.

## Beispiel-Schema (Testfixture)

- **v1**: `name` (string, required), `host` (string), `port` (int), `mode` (enum `fast|safe`)
- **v2**: + `timeoutMs` (int, optional, default 5000), + `labels` (Array von `{id, key, value}`, default `[]`)
  - `down`: beide entfernen
- **v3**: `host`+`port` → `url` (derived, nur wenn nicht gesetzt: `http://{host}:{port}`), `mode` → `profile` (enum `PERF|SAFE`, fast→PERF, safe→SAFE)
  - `down`: `url` parsen nach `host`/`port`, `profile` zurückmappen

Gespeicherter Ausgangszustand:
```json
{"name":"Sensor Halle 3","url":"http://10.0.4.12:8080","profile":"PERF","timeoutMs":30000,
 "labels":[{"id":"l1","key":"zone","value":"A"},{"id":"l2","key":"owner","value":"ops"}]}
```

## Pflicht-Testszenarien

| # | Szenario | Erwartung |
|---|---|---|
| 1 | v1 ändert `port` auf 9090 | `url` → `:9090`, `timeoutMs` 30000 und `labels` bleiben |
| 2 | v1 schickt `down(stored,1)` unverändert | No-op, keine neue Revision |
| 3 | v1 setzt `mode` auf `safe` | `profile` → `SAFE` |
| 4 | v2 ändert `timeoutMs`, löscht `l1`, ändert `l2.value`, fügt `l3` hinzu | genau diese 4 Ops |
| 5 | Paralleler Write mit `If-Match` auf alte Revision, `url`-Host inzwischen geändert, v1 ändert Port | 409 Konflikt auf `url` |
| 6 | Naiver Replace (nur als Gegenprobe im Test) | würde `timeoutMs`/`labels` verlieren |
| 7 | Gespeicherte `url` hat Pfad `https://…/api`, v1 ändert Port | 422 aus dem Fidelity-Check (Pfad ginge verloren) |
| 8 | v1-Client lässt optionale Felder weg (omitempty) | kein Löschen |
| 9 | Create über v1 | gültiges v3-Objekt mit Defaults/abgeleiteten Werten |
| 10 | Write in Version mit Status `READ_ONLY` | 410 |

Property-Tests (jqwik): für jede unterstützte Version K und generierte vN-Dokumente
- `up(down(x, K), K) == x` außer für Felder, die als lossy oder hidden deklariert sind
- Write von `down(stored, K)` unverändert ergibt immer No-op

## Bekannte Grenzen (bewusst nicht gelöst)

- Nicht-injektive `down`-Mappings (z.B. neuer Enum-Wert → Fallback): alter Client kann den Fallback-Wert nicht explizit setzen.
- Semantische Kopplung ohne Ableitung (z.B. `timeZone` ändert Bedeutung von `schedule`) erkennt kein Diff.
- Reihenfolge in Arrays mit IDs wird nicht gediffed.
- Atomare Felder in vN bestimmen die Konfliktgranularität.

## Nicht im Prototyp

Echte Datenbank, Auth, Multi-Tenancy, Schema-Definition als YAML-Dateien, CI-Pipeline.
