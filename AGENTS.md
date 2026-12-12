# BornQuiz – Development Guidelines

## 1. Project philosophy
- Projektet er både et uddannelsesprojekt og en funktionel quizapplikation.
- Prioritér læsbar og vedligeholdelsesvenlig kode i begge projekter.
- Følg KISS (Keep It Simple), DRY (Don't Repeat Yourself) og YAGNI (You Aren't Gonna Need It) i begge projekter.
- Undgå overengineering, unødvendige abstraktioner og for tidlig optimering.
- Implementér ikke fremtidig funktionalitet uden eksplicit instruktion.

### Arkitektur – Thin Client, Fat Server

- Placér primært forretningslogik, spilregler, pointberegning, sikkerhed og datavalidering i backend. Genbrug backendens regler fra frontend gennem de eksisterende grænseflader.
- Hold frontendens ansvar til præsentation, brugerinteraktion, navigation og nødvendig lokal tilstand. Flyt kompleksitet til backend, når den hører til serverens ansvar og giver en enklere arkitektur.

### Frontendens enkelhed

Den kommende eksamen omhandler udelukkende frontend og bygger på syv ugers undervisning i grundlæggende frontendudvikling.

- Skriv så kort, enkel og letforståelig JavaScript- og React-kode som muligt, samtidig med at den ønskede funktionalitet bevares. Foretræk grundlæggende mønstre, som en datamatikerstuderende kan forklare og vedligeholde.
- Prioritér kodeforståelighed frem for maksimal robusthed. Begræns defensiv kode til relevante fejlscenarier, og acceptér dokumenterede begrænsninger, når alternativerne gør frontenden uforholdsmæssigt kompliceret. Bevar grundlæggende sikkerhed og centrale spilregler.

### Backend

Backend er uden for den kommende eksamens omfang. Mere omfattende eller avanceret backendkode er acceptabel, når den har et konkret formål, forbedrer sikkerheden eller forenkler frontenden.

## 2. Project specification
- Den fælles projektspecifikation findes i `quiz-frontend/PROJECT.md` i vores workspace og gælder for både frontend og backend.
- Læs PROJECT.md, inden du implementerer funktionelle ændringer.
- Betragt PROJECT.md som den autoritative kilde til vedtagne produkt- og designbeslutninger.
- Indhent godkendelse, inden du afviger fra projektspecifikationen.
- Gør opmærksom på eventuelle uoverensstemmelser mellem eksisterende kode, opgavebeskrivelsen og projektspecifikationen.
- Implementér ikke funktionalitet alene fordi den er beskrevet i PROJECT.md. Afvent en konkret opgave.
- Ændr ikke PROJECT.md uden brugerens godkendelse.
- Hvis PROJECT.md ikke er tilgængelig, skal du gøre brugeren opmærksom på det.

## 3. Scope and implementation
- Undersøg den eksisterende kode og arkitektur, inden du foretager ændringer.
- Genbrug eksisterende funktionalitet, hvor det giver mening.
- Følg projektets eksisterende navngivning, struktur og konventioner.
- Foretag kun ændringer, der er relevante for den aktuelle opgave.
- Undgå urelateret refaktorering.
- Bevar eksisterende funktionalitet, medmindre andet er aftalt.
- Kontrollér konsekvenserne af ændringer for både frontend og backend.

## 4. Autonomy and decision-making
- Træf selvstændigt mindre tekniske beslutninger inden for opgavens rammer.
- Indhent godkendelse, inden du foretager væsentlige ændringer af arkitektur, datamodel, API-kontrakter, WebSocket-protokol, sikkerhed eller aftalt spilmekanik.
- Indhent godkendelse, inden du tilføjer nye afhængigheder.
- Ved væsentlige beslutninger skal du kort forklare problemet, relevante alternativer og din anbefaling.
- Gør opmærksom på væsentlige uklarheder frem for at gætte.
- Brugeren har altid den endelige beslutningsret.

## 5. Code quality and language
- Brug beskrivende navne på klasser, metoder, funktioner, komponenter og variabler.
- Sørg for, at hver klasse, funktion og komponent har et klart ansvar.
- Undgå unødvendig kodeduplikering, men opret ikke abstraktioner uden et konkret behov.
- Skriv kun kodekommentarer, når de tilfører reel værdi.
- Brug engelsk til kodenavne og kodekommentarer.
- Brug dansk til brugerrettet tekst i applikationen.
- Kommunikér med brugeren på dansk.

## 6. Testing and verification
- Afvikl relevante tests, builds og lint-kontroller efter kodeændringer, hvor det er muligt. Brug sandkassen til forberedelse og afvikling, og bed kun om udvidede tilladelser, når en nødvendig kontrol kræver det.
- Når en nødvendig testsekvens kræver adgang uden for sandkassen, så saml så vidt muligt kontrol af testmiljø, Docker og backend, relevante testkørsler og browserprøver samt oprydning i én afgrænset godkendelsesanmodning. Angiv formålet, de nødvendige trin og de midlertidige ressourcer, som sekvensen bruger.
- Brug et isoleret testmiljø, og ryd sekvensens egne midlertidige ressourcer op, også ved fejl. Følg de eksisterende godkendelses- og sikkerhedsregler for hvert trin.
- Tilføj eller opdatér relevante tests ved ændring af funktionalitet.
- Ændr aldrig tests blot for at få dem til at bestå.
- Bevar grundlæggende sikkerhed, nødvendig validering og fejlhåndtering for almindelige fejl. Afklar og dokumentér eventuelle bevidste begrænsninger i håndteringen af sjældne fejlscenarier.
- Rapportér, hvilke kontroller der faktisk er afviklet, og hvad resultatet var.
- Rapportér eventuelle fejl og kontroller, der ikke kunne afvikles.
- Skeln tydeligt mellem kodegennemgang og funktionalitet verificeret gennem afvikling.

## 7. Git, database and security
- Kør Git-kommandoer direkte fra det relevante projekts arbejdskatalog, fx `git status` og `git commit`.
- Bevar brugerens eksisterende ændringer, herunder ikke-committede ændringer.
- Anvend aldrig destruktive Git-kommandoer uden eksplicit godkendelse.
- Foretag aldrig commit, push eller deployment uden eksplicit tilladelse.
- Foretag aldrig destruktive databaseændringer uden eksplicit godkendelse.
- Brug aldrig produktionsdatabasen til udviklingstests uden eksplicit tilladelse.
- Eksponér aldrig adgangskoder, tokens, API-nøgler eller andre hemmeligheder.
- Foretag ikke ændringer af produktionskonfiguration eller deploymentpipeline uden godkendelse.

## 8. Completion and reporting
- Gennemgå dine ændringer, inden du afslutter en opgave.
- Opsummér kort, hvad der er implementeret.
- Angiv, hvilke filer der er oprettet, ændret eller slettet.
- Forklar væsentlige tekniske beslutninger og deres begrundelse.
- Rapportér testresultater, kendte begrænsninger og eventuelle resterende problemer.
- Foreslå relevante forbedringer separat frem for at implementere dem uopfordret.