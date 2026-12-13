# config-proto

Prototyp für versionierte JSON-Configs mit Diff-basiertem Schreiben über Schema-Versionen hinweg.
Spezifikation: [SPEC.md](SPEC.md), Arbeitsregeln: [CLAUDE.md](CLAUDE.md).

```
./gradlew build         # Build + alle Tests (Windows: .\gradlew build)
./gradlew bootRun       # API und Datenbrowser auf http://localhost:8080
```

Voraussetzung: JDK 21, erreichbar über `JAVA_HOME`. Gradle selbst lädt der Wrapper.

## Aufbau

| Paket | Inhalt |
|---|---|
| `engine/` | Spring-freie Kern-Engine: `SchemaRegistry` (+ Startprüfungen in `SchemaChecks`), `FieldDeclaration`, `DeclaredMigration` (leitet Migrationen ab), `Template` (Vorlagen), `Migration` (eigener Code), `MigrationSteps` (Block `migration`), `SchemaUpgrade`, `EnumMapping`, `JsonDiff`, `DeltaApplier`, `Normalizer`, `Validator`, `FidelityCheck`, `WritePipeline`, `MergePatch`, `VersionLifecycle` |
| `schema/` | JSON-Format der Schemas (`SchemaJson`) und der Ordner dazu (`SchemaDirectory`), ohne Spring |
| [`schemas/`](schemas) (Projektordner) | die Schemas, mit denen die App startet, ein Unterordner je Schema: `sensor` mit v1–v3 aus SPEC.md. Die Tests nutzen eigene Dateien in `src/test/resources/schemas` |
| `store/` | In-Memory-Store mit begrenzter Revisionshistorie (ETag = Revisionsnummer) |
| `api/` | Controller, `ConfigService`, `SchemaCatalog` (gültige Schemas), Fehler-Mapping, `config.*`-Properties, `BrowserController` |
| `resources/static/` | Datenbrowser (HTML, CSS, JavaScript ohne Build-Schritt) |

## Mehrere Schemas

Jedes Schema hat eine **ID**, die es eindeutig bezeichnet, und seine eigene Versionsreihe. `sensor` v2 und `gateway` v2
haben nichts miteinander zu tun. Erlaubt sind Kleinbuchstaben, Ziffern und Bindestriche (höchstens 64 Zeichen).

Jede Config gehört zu genau einem Schema. Es wird beim Anlegen mit dem Header `Config-Schema` genannt und ändert sich
danach nicht mehr:

```
curl -X POST http://localhost:8080/configs -H "Config-Schema: sensor" -H "Config-Schema-Version: 3" \
     -H "Content-Type: application/json" -d '{"name": "Halle 3"}'
```

| Header | `POST /configs` | `GET`, `PUT`, `PATCH /configs/{id}` |
|---|---|---|
| `Config-Schema` | nötig; fehlt er oder ist die ID unbekannt → 400 | darf fehlen; nennt er ein anderes Schema als das der Config → 400 |
| `Config-Schema-Version` | fehlt er, gilt die neueste Version des Schemas | ebenso |

Jede Antwort auf `/configs` nennt beide Header, auch Fehler, soweit Schema und Version bekannt sind. Dazu kommt, wie es um
die Version steht, siehe [Was Clients vom Ende erfahren](#was-clients-vom-ende-erfahren).

| Aufruf | Ergebnis |
|---|---|
| `GET /schemas` | alle Schemas mit ihren Versionen und deren Status |
| `GET /schemas/{id}` | dasselbe für ein Schema |
| `GET /schemas/{id}/versions/{version}` | Definition einer Version, wie sie in der Datei steht |
| `POST /schemas` | neues Schema (unbekannte `id`, `version` 1) oder nächste Version eines vorhandenen |
| `POST /schemas/preview` | zeigt, was `POST /schemas` mit demselben Body täte, und speichert nichts, siehe [Vorschau](#vorschau) |

## Datenbrowser

Läuft mit der App unter <http://localhost:8080/> und aktualisiert sich selbst:

- **Schemas:** je Schema alle Versionen nebeneinander, jede Zeile zeigt ein Feld über die Versionen hinweg
  (`host` + `port` → `url`) mit Typ, Default, Mapping und Art der Migration.
- **Configs:** Verlauf mit den Änderungen jeder Revision und der Version, über die geschrieben wurde. Darunter der
  Stand, wie ihn jede Version sieht, mit Markierung für Defaults und unvollständig sichtbare Werte.
- **Neues Schema / Neue Version anlegen:** beides geht über `POST /schemas`. **Vorschau** zeigt vorher, was mit
  den gespeicherten Configs passieren würde.
- **Ändern / Neue Config:** schreibt über die normale API als Client einer beliebigen Version, auch mit If-Match auf
  eine alte Revision. Konflikte (409) und Ablehnungen (422) werden im Klartext angezeigt.

Die Daten dafür kommen von `/browser/schemas` und `/browser/configs[/{id}]`. Diese Endpunkte sind nur für Menschen
gedacht, nicht Teil der Client-API, und wie der ganze Prototyp ohne Zugriffsschutz.

## Was passiert mit weggelassenen Werten?

| Aufruf | Weggelassenes Feld | `null` |
|---|---|---|
| `POST /configs` (neu) | wird nicht gespeichert; ein Default erscheint beim Lesen; Pflichtfeld → 422 | wie weggelassen; Pflichtfeld → 422 |
| `PUT` / `PATCH` (bestehend) | bleibt unverändert | löscht ein optionales Feld bzw. setzt es auf den Default |

Ausnahme sind Listen: Schickt ein Client `labels`, gilt die Liste als vollständig, fehlende Einträge werden gelöscht.
Fehlt `labels` ganz, bleibt die Liste unverändert.

## Entscheidungen, wo SPEC.md Spielraum lässt

1. **Normalisierung beim Schreiben braucht base'.** „Weglassen ist kein Löschen“ geht nur, wenn ein
   fehlendes Feld in `w` mit dem Wert aus `base'` aufgefüllt wird. `null` heißt „löschen“ (nur optional;
   danach greift ein vorhandener Default). Unbekannte Felder der Client-Version → 422.
2. **Konflikt vs. verlustbehaftete Lens.** SPEC: Konflikt, wenn `stored[p]` weder `from` noch `to` ist.
   Ohne If-Match unterscheidet sich `stored[p]` aber auch dann von `from`, wenn die Lens die Basis nicht
   verlustfrei durch vK transportiert (Szenario 7: `https://…:8443/api` kommt als `http://…:8443` zurück).
   Deshalb wird gegen die echte Basis `rev[p]` geprüft:
   - `stored[p] != rev[p]` und `!= from` → parallele Änderung → **409** (bzw. Policy)
   - `stored[p] == rev[p]`, aber `rev[p] != from` → Lens-Verlust → **422** (Fidelity), Pfad in vK (`port`)
3. **Fidelity-Check prüft zusätzlich Nachbarwerte.** Weicht `echo` an einem *nicht* geänderten Pfad von
   `w'` ab und ist das nicht durch den aktuellen Stand erklärt, ist das ein 422. Beispiel: v1 löscht `host`
   → `url` entfällt → `port` ginge verloren.
4. **`derived` + `down`.** Die Regel „derived → down: drop“ gilt für abgeleitete Felder, deren Quellfelder
   in derselben Version weiter existieren. Ersetzt ein Feld seine Quellen (`url` ersetzt `host`/`port`),
   muss es sie in `replaces` deklarieren und `down: map|lossy` haben – sonst könnten alte Clients sie nie
   wieder lesen.
5. **Konflikte werden gegen effektive Werte geprüft** (vN-normalisiert mit Defaults), geschrieben wird in
   das rohe Dokument. So werden Defaults mit `materializeDefault: false` nicht nebenbei gespeichert.
6. **PATCH** wendet den Merge Patch auf `normalize(down(rev, K))` an und lässt `null` als explizites
   Löschen stehen (sonst würde es beim PUT-Pfad als „weggelassen = unverändert“ verschluckt).
7. **Versionen:** unbekannt und älter als das Fenster → 410, neuer als die neueste → 400.
   `STORED_WINS`/`CLIENT_WINS` melden aufgelöste Konflikte im Header `Config-Conflicts-Resolved`.
8. **Migrationen werden aus den Deklarationen abgeleitet** (siehe nächster Abschnitt). Lässt ein
   Schritt ein Feld zurück, das die Zielversion nicht kennt, bricht er mit einem Fehler ab.
9. **Schemas als JSON statt Java.** SPEC.md nennt Schema-Dateien „nicht im Prototyp“; inzwischen kommen sie aus
   Dateien und über `POST /schemas`. Die Beispiel-Schemas dort sind inhaltlich unverändert die aus SPEC.md.
10. **Mehrere Schemas.** SPEC.md kennt nur eines. Deshalb braucht `POST /configs` zusätzlich `Config-Schema`, und
    `GET /schemas` liefert eine Liste von Schemas statt einer Liste von Versionen.
11. **Neue Enum-Werte ohne Mapping.** SPEC.md verlangt für jeden ein `down`-Mapping. Stattdessen sehen alte Clients
    `UNKNOWN_MIGRATION`. Damit entfällt auch die dort genannte Grenze, dass ein alter Client den Ersatzwert nicht
    ausdrücklich setzen kann; mit `enumDownMapping` gilt sie weiter.

## Schema ändern

Jede Version ist eine Datei `schemas/<id>/v<N>.json` (Ordner einstellbar über `config.schema-dir`). Sie nennt **nur, was
sich gegenüber der vorigen Version ändert**; alles andere bleibt. Eine neue Version kommt auf zwei Wegen dazu, ein neues
Schema genauso, nur mit neuer `id` und `version` 1:

- **Datei** `sensor/v4.json` in den Ordner legen und die App neu starten. Ungültige Schemas verhindern den Start.
- **`POST /schemas`** mit demselben JSON, gilt sofort ohne Neustart:

```
curl -X POST http://localhost:8080/schemas -H "Content-Type: application/json" --data-binary @v4.json
```

```json
{
  "id": "sensor",
  "version": 4,
  "fields": [
    { "name": "region", "type": "string", "default": "eu" },
    { "name": "profile", "type": { "enum": ["PERF", "SAFE", "ECO"] }, "enumDownMapping": { "ECO": "SAFE" } }
  ]
}
```

Das ergänzt `region` und erweitert das vorhandene Enum `profile`. Bei einem vorhandenen Feld bleiben nicht genannte
Eigenschaften erhalten, `null` entfernt eine. Die Definitionen liefert
`GET /schemas/{id}/versions/{version}`.

**Version:** `id` (Schema, zu dem sie gehört), `version`, `fields`, `removes` (Namen ersatzlos entfallender Felder, nur mit `major`), `migration` (siehe
unten), `supportedFrom` (älteste weiter unterstützte Version, siehe [Breaking Changes](#breaking-changes)), `retire` (geplantes Ende
älterer Versionen, siehe [unten](#alte-versionen-planmäßig-beenden)), `major` (Standard:
`false`). Unbekannte Eigenschaften sind Fehler, damit Tippfehler auffallen.

**Feld:**

| Eigenschaft | Bedeutung |
|---|---|
| `name`, `type` | Typ: `"string"`, `"int"`, `{"enum": ["a", "b"]}`, `{"object": [Felder]}`, `{"array": Typ}`; Felder in Objekten kennen nur `name`, `type`, `required`, `default` |
| `required` | Pflichtfeld. Ein neues braucht `default`, `derived` oder `"creatableFromOlder": false`. Ausnahme: Es benennt genau ein Pflichtfeld ohne `default` um |
| `default` | fester Wert, wenn nichts gesetzt ist; gespeichert wird er nur mit `"materializeDefault": true` |
| `derived` | Vorlage aus Feldern der vorigen Version, wenn nichts gesetzt ist: `"http://{host}[:{port}]"`. `[…]` entfällt, wenn darin ein Wert fehlt, `\\` hebt Sonderzeichen auf |
| `replaces` | Felder der vorigen Version, an deren Stelle dieses tritt |
| `down` | was ältere Versionen sehen: `drop` nichts (Standard), `map` den Wert im ersetzten Feld, `lossy` dasselbe mit Verlust (nur mit `major`) |
| `downPattern` | Gegenstück zu `derived`: regulärer Ausdruck für den ganzen Wert mit einer benannten Gruppe je ersetztem Feld, siehe `url` in [v3.json](schemas/sensor/v3.json) |
| `downRule` | Erklärung für Menschen, erscheint im Datenbrowser |
| `enumDownMapping` | neuer Enum-Wert → Wert, den ältere Versionen sehen. Ohne Eintrag sehen sie `UNKNOWN_MIGRATION`, siehe [unten](#neue-enum-werte-und-alte-clients) |
| `enumUpMapping` | alter → neuer Enum-Wert, nur nötig, wo `enumDownMapping` nicht eindeutig umkehrbar ist |
| `creatableFromOlder` | `false`: neue Configs gehen nur ab dieser Version (Standard: `true`) |
| `enumOverwritableFromOlder` | `false`: alte Clients dürfen neue Enum-Werte nicht ersetzen, siehe [unten](#neue-enum-werte-und-alte-clients) (Standard: `true`) |

**Umrechnen: `migration`.** Was sich nicht an einem einzelnen Feld ausdrücken lässt, kommt in diesen Block der Version,
immer für beide Richtungen. `up` rechnet von der vorigen Version hierher, `down` zurück:

```json
{
  "id": "sensor",
  "version": 4,
  "major": true,
  "fields": [
    { "name": "firstName", "type": "string", "replaces": ["name"], "down": "map" },
    { "name": "lastName", "type": "string", "replaces": ["name"], "down": "map" },
    { "name": "timeoutS", "type": "int", "default": 5, "replaces": ["timeoutMs"], "down": "lossy" }
  ],
  "migration": {
    "up": [
      { "split": "name", "pattern": "(?<firstName>\\S+)(?: (?<lastName>.+))?" },
      { "scale": "timeoutMs", "to": "timeoutS", "divisor": 1000 }
    ],
    "down": [
      { "set": "name", "template": "{firstName}[ {lastName}]" },
      { "scale": "timeoutS", "to": "timeoutMs", "factor": 1000 }
    ]
  }
}
```

| Schritt | Wirkung |
|---|---|
| `set`, `template` | setzt ein Feld aus einer Vorlage wie bei `derived` |
| `split`, `pattern` | zerlegt den ganzen Wert; jede benannte Gruppe füllt das gleichnamige Feld |
| `scale`, `to`, `factor`, `divisor` | Ganzzahl mal `factor` durch `divisor` (je Standard 1), kaufmännisch gerundet |
| `set`, `expr` | setzt ein Feld auf das Ergebnis eines Ausdrucks, siehe [unten](#rechnen-expr) |

- **Typ ändern:** Ergebnisse werden in den Typ des Zielfelds umgewandelt. `port` von Zahl auf Text ist also
  `{ "set": "port", "template": "{port}" }` in beiden Richtungen, mit `"type": "string", "down": "map"` am Feld.
- **Gleicher Name, andere Einheit** geht ebenso: Feld mit `down` nennen und in beiden Richtungen umrechnen.
- Alle Schritte lesen das Dokument, wie es vorher war; die Reihenfolge ist egal.
- Rundet ein Schritt in `down`, muss das Feld `"down": "lossy"` haben.
- **Was sich nicht umrechnen lässt, geht nicht still verloren:** Beim Hochladen wird die Version abgelehnt, beim Schreiben
  über eine alte Version gibt es 422, beim Lesen fehlt der Wert.
- Ein `default` wird nicht umgerechnet; am neuen Feld in der neuen Einheit angeben.

### Vorschau

Eine hochgeladene Version lässt sich nicht mehr ändern. `POST /schemas/preview` nimmt dasselbe JSON, speichert nichts und
antwortet für jede Config des Schemas:

| Eigenschaft | Inhalt |
|---|---|
| `before`, `after` | Config in der bisher neuesten und in der neuen Version |
| `problems` | weshalb die Version wegen dieser Config abgelehnt würde, mit Feld und Begründung |
| `olderVersions` | was Clients älterer Versionen danach anders sähen (`changes`) oder weshalb sie die Config nicht mehr lesen könnten (`error`) |
| `lostRevisions` | alte Revisionen, die aus der Historie fielen |

`accepted` sagt, ob der Upload beim jetzigen Stand durchginge, `versions` zeigt Status und Zeitpunkte aller Versionen danach.
Eine ungültige Definition ergibt denselben Fehler wie beim Hochladen. Geprüft werden nur die gespeicherten Configs: Was
`down` mit einem Wert macht, den noch niemand gespeichert hat, zeigt die Vorschau nicht.

### Rechnen: `expr`

Für Bedingungen, Rechnungen über mehrere Felder und Änderungen in Objekten und Listen gibt es Ausdrücke in
[JSONata](https://docs.jsonata.org). Sie sehen das ganze Dokument der Ausgangsversion:

```json
{
  "id": "sensor",
  "version": 4,
  "major": true,
  "fields": [
    { "name": "speed", "type": { "enum": ["fast", "normal", "slow"] }, "default": "normal",
      "replaces": ["timeoutMs"], "down": "lossy" },
    { "name": "labels", "down": "lossy", "type": { "array": { "object": [
      { "name": "id", "type": "string", "required": true },
      { "name": "key", "type": "string", "required": true },
      { "name": "value", "type": "string" },
      { "name": "color", "type": "string" } ] } } }
  ],
  "migration": {
    "up": [
      { "set": "speed", "expr": "timeoutMs <= 1000 ? 'fast' : timeoutMs <= 5000 ? 'normal' : timeoutMs ? 'slow'" },
      { "set": "labels", "expr": "[labels.{'id': id, 'key': key, 'value': value, 'color': key = 'zone' ? 'blue' : 'grey'}]" }
    ],
    "down": [
      { "set": "timeoutMs", "expr": "$lookup({'fast': 1000, 'normal': 5000, 'slow': 30000}, speed)" },
      { "set": "labels", "expr": "[labels.{'id': id, 'key': key, 'value': value}]" }
    ]
  }
}
```

- **Fehlende Felder** ergeben nichts, und das Ziel bleibt leer. Vergleiche mit ihnen sind falsch; deshalb prüft `speed`
  am Ende noch `timeoutMs ?`, sonst würde aus „nicht gesetzt“ ein `slow`.
- **Der Typ muss passen.** Anders als bei den festen Schritten wird nichts umgewandelt: `$string(port)`, `$number(port)`
  oder `$round(timeoutMs / 1000)` selbst schreiben.
- **Scheitert ein Ausdruck** oder passt sein Ergebnis nicht, gibt es 422 mit Feld und Grund, auch beim Lesen. Mit
  `$error('…')` geht das absichtlich.
- **Tippfehler** in Feldnamen der obersten Ebene fallen meist schon beim Laden auf, außer in einem Zweig, der für ein
  leeres Dokument nicht durchlaufen wird. Namen innerhalb von Objekten (`labels.kye`) werden nicht geprüft.
- `$now`, `$millis`, `$random` und `$shuffle` sind gesperrt, weil eine Migration immer dasselbe liefern muss.
- **Verlust bleibt verboten.** Schickt ein alter Client `500`, käme über `fast` wieder `1000` heraus: 422. Ebenso wird das
  Hochladen abgelehnt, wenn ein gespeicherter Wert so nicht erhalten bliebe.
- Sieht eine alte Version nur einen Teil eines Felds (hier `labels` ohne `color`), gehört `"down": "lossy"` ans Feld.

### Breaking Changes

Was sich umrechnen lässt, rechnet die App um, und alte Clients merken nichts davon. Für den Rest:

| Änderung | Vorgehen |
|---|---|
| Umbenennen | `{ "name": "title", "type": "string", "required": true, "replaces": ["name"], "down": "map" }`; alte Clients lesen und schreiben den Wert weiter unter dem alten Namen |
| Zusammenlegen, aufteilen | `replaces` mit `derived` oder `migration` |
| Typ oder Einheit ändern | `migration` in beide Richtungen |
| Neuer Enum-Wert | nichts zu tun: alte Clients sehen `UNKNOWN_MIGRATION`. Gibt es einen gleichwertigen alten Wert: `enumDownMapping` |
| Enum-Wert entfällt | zuerst die Configs ändern, die ihn noch nutzen; vorher wird die Version abgelehnt |
| Neues Pflichtfeld | `default`. Gibt es keinen sinnvollen: `"creatableFromOlder": false` und vorhandene Configs mit `migration.up` füllen. Alte Clients können dann ändern, aber nichts Neues anlegen |
| Pflichtfeld entfällt | Ersatzwert für alte Clients **oder** alte Versionen abschalten, siehe unten |
| Feld bekommt eine andere Bedeutung | neues Schema mit eigener `id`; die Configs muss man selbst übertragen |

**Pflichtfeld entfernen.** Alte Clients bekämen unvollständige Dokumente und könnten nichts mehr schreiben. Deshalb
verlangt die App eine Entscheidung, sonst wird die Version abgelehnt (422) bzw. die App startet nicht:

```json
{ "id": "sensor", "version": 4, "major": true, "removes": ["name"],
  "migration": { "down": [ { "set": "name", "expr": "'entfallen'" } ] } }
```

Alte Clients lesen hier immer `entfallen` und können die übrigen Felder weiter ändern, aber weder `name` setzen noch
Configs anlegen (422).

Der Ersatzwert kann auch aus einem anderen Feld kommen, z.B. `"expr": "code ? code : 'unbekannt'"`. Er gilt nur beim
Lesen. Bedeutet das andere Feld dasselbe, ist es eine Umbenennung und gehört in `replaces`, dann geht auch Schreiben.

Oder die alten Versionen enden:

```json
{ "id": "sensor", "version": 4, "major": true, "removes": ["name"], "supportedFrom": 4 }
```

Alle Versionen vor `supportedFrom` sind sofort `GONE`, Lesen und Schreiben ergeben 410. Das geht auch ohne entferntes Feld,
braucht immer `major`, gilt für alle späteren Versionen weiter und lässt sich nicht zurücknehmen. Es hat Vorrang vor dem
Status unter `config.schemas`. Für einen sanften Übergang das Ende vorher mit `retire` ankündigen.

- `removes` löscht die Werte sofort aus allen Configs und ihrer Historie.
- Geprüft werden nur Felder, die ganz entfallen. Wird ein Pflichtfeld **optional**, kann es in einzelnen Configs fehlen;
  alte Clients lesen diese dann ohne das Feld.

### Alte Versionen planmäßig beenden

Mit `retire` legt eine neue Version fest, wann ältere enden. Sobald sie hochgeladen ist, läuft die Frist:

```json
{ "id": "sensor", "version": 4, "fields": [],
  "retire": { "olderThan": 4, "readOnlyFrom": "2027-03-01T00:00:00Z", "goneFrom": "2027-05-01T00:00:00Z" } }
```

| Eigenschaft | Wirkung auf alle Versionen vor `olderThan` |
|---|---|
| `deprecatedFrom` | ab dann `DEPRECATED`: alles geht, jede Antwort kündigt das Ende an. Fehlt es bei `POST /schemas`, trägt der Server den Zeitpunkt des Hochladens ein; in einer Datei muss es stehen |
| `readOnlyFrom` | ab dann `READ_ONLY`: Lesen geht, Schreiben ergibt 410. Darf fehlen |
| `goneFrom` | ab dann `GONE`: auch Lesen ergibt 410. Darf fehlen, solange das Ende offen ist |

- **Kein Hintergrundjob:** Der Status ergibt sich bei jedem Aufruf aus Uhrzeit und Datum.
- **Verschieben ohne Neustart:** Eine weitere Version mit neuem `retire` hochladen. Betreffen mehrere Pläne eine Version, gilt
  der neueste, auch wenn sie nach dem alten schon abgeschaltet war. Nur der Beginn der Ankündigung bleibt der früheste.
- **Verschieben im Betrieb:** Zeitpunkte unter `config.schemas` gehen dem Plan vor, einzeln je Version und Zeitpunkt.
  Das braucht einen Neustart.
- **Endgültig ist nur `supportedFrom`.** Solange eine Version bloß geplant endet, muss die neueste in sie umrechenbar
  bleiben. Ein Pflichtfeld entfällt also erst in einer späteren Version, zusammen mit `supportedFrom`.
- Liegt `readOnlyFrom` oder `goneFrom` beim Hochladen schon in der Vergangenheit, wird die Version abgelehnt (422). Ein
  Tippfehler im Jahr würde sonst alle alten Clients sofort aussperren.

### Was Clients vom Ende erfahren

| Header | Wann | Inhalt |
|---|---|---|
| `Config-Schema-Status` | immer | `SUPPORTED`, `DEPRECATED`, `READ_ONLY` oder `GONE` für die Version des Clients |
| `Config-Schema-Latest` | immer | neueste Version des Schemas |
| `Deprecation` | ab `DEPRECATED` | seit wann, z.B. `@1799056800` (RFC 9745) |
| `Config-Schema-Read-Only-From` | ab `DEPRECATED`, falls geplant | ab wann Schreiben endet, z.B. `2027-03-01T00:00:00Z` |
| `Sunset` | ab `DEPRECATED`, falls geplant | ab wann auch Lesen endet, z.B. `Sat, 01 May 2027 00:00:00 GMT` (RFC 8594) |
| `Link` | ab `DEPRECATED` | `</schemas/sensor>; rel="deprecation"`, die Übersicht aller Versionen mit Status und Zeitpunkten |

Ein 410 und jede Antwort auf eine unbekannte Version nennen im Body zusätzlich `latestVersion` und `supportedVersions`
(alle, in denen gerade gelesen und geschrieben werden kann).

### Regeln für neue Versionen

**Was beim Hochladen passiert.** Gespeichert wird immer in der neuesten Version, also werden alle Configs dieses Schemas
samt Historie sofort angehoben. Revisionsnummern und ETags bleiben gültig. Nur alte Revisionen, die sich nicht verlustfrei umwandeln
lassen, fallen samt ihren Vorgängern aus der Historie (Warnung im Log, If-Match darauf ergibt 412). Clients ohne `Config-Schema-Version` bekommen ab dann die neue
Version. Danach liegt die Definition als Datei im Schema-Ordner.

| Antwort | Grund |
|---|---|
| 201 | übernommen, `Location: /schemas/sensor/versions/4` |
| 409 | Version gibt es schon; veröffentlichte Versionen sind unveränderlich |
| 422 | Definition ungültig (`errors`), unbekannte `id` mit einer anderen `version` als 1, oder gespeicherte Werte gingen verloren bzw. wären ungültig (`violations`, mit Config). Es ändert sich nichts |

Der Endpunkt hat wie der ganze Prototyp keinen Zugriffsschutz. Wer ihn erreicht, kann das Schema für alle ändern und
mit einem ungünstigen `pattern` oder `expr` die App ausbremsen. Er ist nur für vertrauenswürdige Absender gedacht.

**Alte Dateien nicht löschen:** Jede Version baut auf der vorigen auf. Abgeschaltet wird eine Version mit
`supportedFrom` in einer neueren oder über ihren Status (`GONE`).

**Java statt JSON.** Nötig ist das kaum noch, geht aber weiterhin über die Schnittstelle `Migration`: als Spring-Bean
`new SchemaMigration("sensor", Migration.of(…))` für den betroffenen Schritt registrieren und die Version als Datei zusammen damit ausliefern. Fehlt eines von beiden, startet
die App nicht.

**Abgeleitete Felder und alte Clients.** Bleiben die Quellfelder bestehen (`title` aus `name`), zieht der abgeleitete Wert
mit, wenn ein alter Client die Quelle ändert. Hat jemand ihn selbst gesetzt, wird die Änderung des alten Clients mit
422 abgelehnt, statt den eigenen Wert zu überschreiben.

### Neue Enum-Werte und alte Clients

Kennt eine alte Version einen gespeicherten Enum-Wert nicht, liest ihr Client `UNKNOWN_MIGRATION`. **Jeder Client muss
diesen Wert von Anfang an kennen**, er gehört zu jedem Enum, auch wenn er nicht im Schema steht. Am besten zeigt der
Client ihn als „unbekannt“ an und bietet ihn nicht zur Auswahl an.

- **Zurückschicken heißt „nicht ändern“**, bei `PUT` und `PATCH`. Das gilt auch, wenn inzwischen jemand anders einen neuen
  Wert gespeichert hat.
- Beim Anlegen zählt er als nicht gesetzt: Es gilt der Default, ohne Default fehlt ein Pflichtfeld (422).
- Gespeichert wird er nie, und Schemas dürfen ihn nicht selbst definieren.
- Einen bekannten Wert (oder `null`) schicken ersetzt den neuen Wert. Soll das nicht gehen, am Feld
  `"enumOverwritableFromOlder": false` setzen; dann gibt es 422. Es zählt die Deklaration der neuesten Version.
- Der Schalter greift nicht bei echten Konflikten (If-Match): dort entscheidet `conflict-policy`, und
  `CLIENT_WINS` überschreibt auch dann.
- Das gilt für Enum-Felder der obersten Ebene, nicht für Enums in Objekten und Listen. Wer dort Werte ergänzt, braucht
  weiterhin `migration`.
- Wird der Wert per Vorlage in einen Text eingesetzt (`"derived": "{name} ({mode})"`), kann ein alter Client die übrigen
  Felder der Vorlage nicht ändern, solange er `mode` nicht kennt (422).

**Mit `enumDownMapping`** sieht v1 statt `UNKNOWN_MIGRATION` einen eigenen Wert, z.B. `b` für `c`. Sinnvoll ist das nur, wenn
beide dasselbe bedeuten, etwa nach einer Umbenennung:

- `b` zurückschicken heißt „nicht geändert“, `c` bleibt gespeichert. Der Client kann `b` also nicht bewusst setzen.
- Hat inzwischen jemand einen anderen Wert gespeichert, überschreibt ihn `b`, sofern der Client kein If-Match schickt.

## Konfiguration

```yaml
config:
  conflict-policy: REJECT          # REJECT | STORED_WINS | CLIENT_WINS
  history-limit: 50
  schema-dir: schemas              # relativ zum Arbeitsverzeichnis
  schemas:
    sensor:                        # ID; gibt es das Schema nicht, startet die App nicht
      versions:
        1: { status: DEPRECATED, deprecation: "2026-06-01T00:00:00Z", sunset: "2027-06-30T00:00:00Z" }
```

`status` gilt mindestens. `deprecation`, `read-only-from` und `sunset` wirken von selbst, sobald sie erreicht sind: v1 ist
also ab dem 30.06.2027 `GONE`. Wer ein Ende oder `DEPRECATED` bzw. `READ_ONLY` einträgt, muss auch `deprecation` angeben (hier
oder in `retire`), sonst startet die App nicht. Die neueste Version kann kein Ende haben.
