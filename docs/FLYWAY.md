# Flyway i BornQuiz

Backendens Flyway-migrationer ligger i [src/main/resources/db/migration](../src/main/resources/db/migration). Flyway anvender samme PostgreSQL-URL og legitimationsoplysninger som Hibernate. Ved almindelig opstart migrerer Flyway databasen, hvorefter Hibernate validerer skemaet. En fejl stopper opstarten.

## Migrationshistorik

| Version | Indhold |
|---|---|
| V1 | Eksporteret 6C-skema med quizzer, spørgsmål, kategorier og brugerkonti |
| V2 | Udvidede sværhedsgradskontroller |
| V3 | Spørgsmålshistorik og lobbyfiltre |
| V4 | Præsentationskvitteringer og konvertering af den gamle rundemarkør |
| V5 | Spørgsmålsadministration |
| V6 | Valgfri spørgsmålsrækkefølge |
| V7 | Genbrug af multiplayer-rum |
| V8 | Sikrer den eksisterende regel om tilladte brugerroller i ældre Hibernate-opdaterede databaser |
| V9 | Tilføjer valgfrie avatar-ID'er til konti og spilleridentiteter |
| V10 | Tilføjer aktiv-status, stabile kategoriikon-id'er og et permanent ikonbibliotek |
| V11 | Tilføjer det serverstyrede starttidspunkt for singleplayerens aktive spørgsmål |
| V12 | Tilføjer holdantal, holdnavne, medlemskab og markering af permanent afgang i [holdspil](HOLDSPIL.md) |

De oprindelige SQL-filer i `docs/` dokumenterer den historiske overgang. De versionsstyrede migrationer har overtaget deres skemaændringer. Flyway håndterer transaktionerne.
V6 og V7 forventer, at de kolonner, der skal tilføjes, ikke allerede findes. Det gør en uventet manuel skemaændring synlig.

`prune-question-presentation-receipts.sql` og `prune-unreferenced-contestants.sql` er vedligeholdelsesscripts og indgår ikke i opstartsmigrationerne.

## Første opstart med en eksisterende database

1. Stop den gamle backend, og sørg for, at automatisk containeropdatering ikke starter den nye backend, før baseline er gennemført.
2. Tag backup af databasen, og gennemfør hele forløbet på en isoleret kopi først. Kontrollér database, skema og brugerrettigheder. Den samme databasebruger skal kunne oprette og ændre skemaobjekter under migration.
3. Med backendens eksisterende forbindelsesindstillinger kører du den skrivebeskyttede kontrol:

   ```powershell
   java -jar app.jar --check-baseline
   ```

   Kontrollen sammenholder eksisterende kolonner, datatyper, nullabilitet og centrale nøgler, kontroller og indekser med de kendte skemaer. Kontrollér også et skemadump og den hidtidige migrationshistorik mod versionsfilerne. Hvis kontrollen afviser skemaet, skal forskellene afklares på en kopi, før der registreres en baseline. Den kendte afvigelse, hvor en ældre lokal database mangler `CHECK`-reglen for `app_users.role`, accepteres kun, når alle eksisterende roller er gyldige. V8 tilføjer derpå reglen, hvis den mangler, uden at ændre brugernes data.
   Ved lokal udvikling kan du også angive `--check-baseline` (og senere `--baseline=7` eller den fundne version) som programargument i IntelliJ's Main-konfiguration.
4. Registrér præcis den version, som kontrollen og migrationshistorikken bekræfter:

   | Eksisterende skema | Engangskommando |
   |---|---|
   | Efter spørgsmålsadministration (produktion) | `java -jar app.jar --baseline=5` |
   | Efter tilføjelse af spørgsmålsrækkefølge | `java -jar app.jar --baseline=6` |
   | Efter tilføjelse af genbrug af spillerum | `java -jar app.jar --baseline=7` |

   Baselinekommandoen gentager skemakontrollen, kræver den korrekte version og registrerer den i `flyway_schema_history`. Kommandoen starter ingen webserver og afvikler ingen versionsmigrationer. Hvis databasen allerede har Flyway-historik, skal den startes normalt.
5. Start backend normalt med `java -jar app.jar` og de sædvanlige miljøvariabler. Fra V5 gennemfører Flyway V6–V12, fra V6 gennemføres V7–V12, og fra V7 gennemføres V8–V12. V8 bevarer den eksisterende rollebegrænsning, når den allerede findes i den kendte form. V9 giver eksisterende konti og spillere `NULL` som avatar-ID. V10 bevarer alle kategorier og spørgsmål, aktiverer eksisterende kategorier og knytter deres hidtidige ikoner til stabile id'er. V11 tilføjer et tomt starttidspunkt på eksisterende quizrækker og bevarer resultater og tidligere gemte pointmodelværdier. V12 lader eksisterende quizzer og deltagere stå uden hold og bevarer alle point. Eksisterende deltagere får `leftgame = false`.

I produktion anvendes `DEPLOYED`, `CONNECTION_STR`, `DB_NAME`, `DB_USERNAME` og `DB_PASSWORD` som hidtil. Til lokal kørsel bruges den eksisterende konfiguration for lokal PostgreSQL. Brug samme miljø både ved kontrollen, baselining og den efterfølgende opstart.

På produktionsserveren kan engangskommandoerne køres gennem den eksisterende Docker Compose-konfiguration, mens PostgreSQL kører og backendens normale container er stoppet. Sørg først for, at den nye Flyway-aktiverede imageversion er tilgængelig. Erstat `BACKEND_SERVICE` med backendens faktiske servicenavn i Compose:

```bash
docker compose run --rm --no-deps BACKEND_SERVICE java -jar /app.jar --check-baseline
docker compose run --rm --no-deps BACKEND_SERVICE java -jar /app.jar --baseline=5
```

Den anden kommando forudsætter, at kontrollen og migrationshistorikken bekræfter V5. Start derefter den normale backendcontainer med den nye imageversion.

En tom database kræver ingen baselinekommando. Flyway opbygger hele skemaet fra V1, hvorefter Hibernate validerer det. Initialiseringen opretter skemaet uden at indsætte testbrugere eller testspørgsmål.

## Fremtidige ændringer

- Opret næste versionsfil, eksempelvis `V12__add_example_column.sql`.
- Opdatér de relevante Hibernate-entiteter og test migrationen på en tom database og en kopi med eksisterende data.
- Tilføj nye migrationer for efterfølgende rettelser. Bevar checksums for tidligere anvendte filer ved at lade dem ligge uændrede.
- Flyway gennemfører endnu ikke anvendte migrationer ved næste normale backendopstart. Automatisk baselining og Flyways clean-kommando er deaktiveret.

De almindelige integrationstests bruger fortsat Hibernates `create-drop` på deres midlertidige testdatabase. `FlywayMigrationTest` afprøver det faktiske migrations- og valideringsflow for nye og eksisterende PostgreSQL-skemaer.
