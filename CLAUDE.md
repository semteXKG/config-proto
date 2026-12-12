# CLAUDE.md

Prototyp: versionierte JSON-Config-Verwaltung mit Diff-basiertem Schreiben über Schema-Versionen hinweg. Die vollständige Spezifikation steht in `SPEC.md` – vor jeder größeren Änderung lesen.

## Stack

* Java 21, Spring Boot 3, Jackson (`JsonNode` für Dokumente), Gradle (Kotlin DSL, Wrapper im Repo)
* Tests: JUnit 5, AssertJ, jqwik für Property-Tests, MockMvc für die REST-Schicht

## Befehle

Immer den Wrapper verwenden (unter Windows `gradlew.bat` bzw. `.\gradlew` in PowerShell). Er braucht ein JDK 21 über `JAVA_HOME`.

* Build + Tests: `./gradlew build`
* Nur Tests: `./gradlew test`
* App starten: `./gradlew bootRun`

## Struktur (Vorschlag)

* `engine/` – reine Logik ohne Spring: `SchemaRegistry`, `Migration` (up/down), `FieldDeclaration`, `JsonDiff`, `DeltaApplier`, `Normalizer`, `FidelityCheck`, `WritePipeline`
* `schema/` – JSON-Format der Schemas; Beispiel-Schema v1–v3 aus SPEC.md liegt in `schemas/`
* `store/` – In-Memory-Store mit Revisionshistorie
* `api/` – Spring-Controller, Header-Handling, Fehler-Mapping (409/412/422/410)

## Regeln

* Die Engine hat keine Abhängigkeit auf Spring. Sie muss ohne Container testbar sein.
* Migrationen sind reine Funktionen: keine Zufallswerte, keine Zeitstempel, kein I/O. Dokumente nie in-place verändern, immer kopieren.
* Fehler nie verschlucken: lieber 422/409 als ein stiller Datenverlust.
* Jedes Szenario aus der Tabelle „Pflicht-Testszenarien“ in SPEC.md bekommt einen eigenen Test. Tests zuerst schreiben.
* Fertig heißt: `./gradlew build` grün, alle 10 Szenarien plus Property-Tests vorhanden und grün.
