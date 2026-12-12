# config-proto

Prototyp für versionierte JSON-Configs mit Diff-basiertem Schreiben über Schema-Versionen hinweg.
Spezifikation: [SPEC.md](SPEC.md), Arbeitsregeln: [CLAUDE.md](CLAUDE.md).

```
./gradlew build         # Build + alle Tests (Windows: .\gradlew build)
./gradlew bootRun       # API auf http://localhost:8080
```

Voraussetzung: JDK 21, erreichbar über `JAVA_HOME`. Gradle selbst lädt der Wrapper.

## Aufbau

| Paket | Inhalt |
|---|---|
| `engine/` | Spring-freie Kern-Engine: `SchemaRegistry` (+ Startprüfungen in `SchemaChecks`), `FieldDeclaration`, `DeclaredMigration` (leitet Migrationen ab), `Migration` (eigener Code), `EnumMapping`, `JsonDiff`, `DeltaApplier`, `Normalizer`, `Validator`, `FidelityCheck`, `WritePipeline`, `MergePatch`, `VersionLifecycle` |
| `schema/example/` | Beispiel-Schema v1–v3 aus SPEC.md |
| `store/` | In-Memory-Store mit begrenzter Revisionshistorie (ETag = Revisionsnummer) |
| `api/` | Controller, `ConfigService`, Fehler-Mapping, `config.*`-Properties |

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
8. **Einfache Migrationen werden aus den Deklarationen abgeleitet** (siehe nächster Abschnitt). Lässt ein
   Schritt ein Feld zurück, das die Zielversion nicht kennt, bricht er mit einem Fehler ab.

## Schema ändern

Neue Felder deklarieren, in eine neue `SchemaVersion` aufnehmen, fertig – solange die Deklaration reicht:

| Deklaration | Abgeleitete Migration |
|---|---|
| `down: DROP` | `down` entfernt das Feld, `up` lässt es weg (der Default greift beim Lesen) |
| `replaces("alt")`, gleicher Typ, `down: MAP` | Umbenennung in beide Richtungen |
| `replaces("alt")` + `enumDownMapping` | Umbenennung und Werte-Mapping in beide Richtungen |
| Enum-Feld mit neuen Werten + `enumDownMapping` | neue Werte werden beim `down` abgebildet |
| Feld entfällt ohne `replaces` (nur Major) | `up` entfernt das Feld |

Ist `enumDownMapping` nicht eindeutig umkehrbar (zwei neue Werte → ein alter), legt `enumUpMapping` fest,
welcher neue Wert beim `up` gilt.

**Neue Enum-Werte und alte Clients.** Kommt in v2 `c` dazu und v1 sieht dafür `b`, gilt für v1-Clients:

- `b` zurückschicken heißt „nicht geändert“, `c` bleibt gespeichert.
- Einen anderen Wert (oder `null`) schicken ersetzt `c`. Soll das nicht gehen, am Feld
  `.enumOverwritableFromOlder(false)` setzen; dann gibt es 422. Es zählt die Deklaration der neuesten Version.
- Der Schalter greift nicht bei echten Konflikten (If-Match): dort entscheidet `conflict-policy`, und
  `CLIENT_WINS` überschreibt auch dann.

Alles andere (berechnete Werte, mehrere Quellfelder, Typwechsel, `LOSSY`) braucht eine eigene `Migration` – nur
für die betroffenen Felder. Fehlt sie, startet die App nicht. Im Beispiel-Schema ist das nur `url`.

## Konfiguration

```yaml
config:
  conflict-policy: REJECT          # REJECT | STORED_WINS | CLIENT_WINS
  history-limit: 50
  versions:
    1: { status: DEPRECATED, deprecation: "2026-06-01T00:00:00Z", sunset: "2027-06-30T00:00:00Z" }
```
