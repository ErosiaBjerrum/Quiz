# Holdspil i BornQuiz

Holdspil bruger de eksisterende REST-ruter og WebSocket-forbindelsen `/ws/quiz/{sessionId}`. Begge multiplayerformer tillader op til 16 spillere inklusive værten. Eksemplerne bruger fiktive ID'er og viser kun de relevante felter.

## Opret og deltag

Værten opretter et rum med `POST /quizzes/rooms`. Et heltal fra 2 til 8 i `teamCount` vælger holdspil og låser holdantallet. Udeladt eller `null` giver Alle mod alle. Singleplayer afviser et angivet holdantal.

```json
{"username":"Ida","numberOfQuestions":5,"difficulties":["EASY"],"teamCount":2}
```

Deltagere bruger fortsat `POST /quizzes/rooms/join` med rumkoden. Begge svar indeholder `teamCount` ved holdspil. Hver klient bruger kun sit eget `participantToken` til godkendelse.

## Lobby og start

`READY`, `PARTICIPANTS_UPDATED` og `REPLAY_LOBBY` indeholder i holdspil også holdantal, holdnavne og offentlige deltager-ID'er. Samme oplysninger findes i `STATE.data` i lobbyen.

```json
{
  "type": "PARTICIPANTS_UPDATED",
  "data": {
    "participants": ["Ida", "Bo", "Liv"],
    "avatarIds": {},
    "canStart": true,
    "teamCount": 2,
    "teamNames": ["Hold 1", "Hold 2"],
    "participantIds": {"Ida": 41, "Bo": 42, "Liv": 43}
  }
}
```

`canStart` beskriver, om rummet er klar. Værten skal være tilsluttet, der skal være mindst én klar spiller pr. hold, og ingen plads må afvente gentilslutning. Værten redigerer fordelingen lokalt og sender den først ved start. Brug deltager-ID'er fra den aktuelle lobby. En ny spiller med et tidligere brugt navn får et nyt ID.

```text
START:{"teams":[{"number":1,"name":"Nord","participantIds":[41,42]},{"number":2,"name":"Syd","participantIds":[43]}]}
```

Serveren validerer afsender, samtlige holdnumre og præcis ét hold pr. deltager inklusive værten. Hvert hold skal have mindst ét medlem. Holdnavne skal være på 1–15 tegn efter trimning og unikke uanset store og små bogstaver. Ved fejl modtager afsenderen `ERROR` med `data.message`. En afvist fordeling gemmes ikke. Alle mod alle bruger stadig `START` uden JSON.

## Spørgsmål, svar og gentilslutning

`QUESTION.data` indeholder spillerens eget hold. Holdnummeret bestemmer farven i temaet. Svar og tidsfrister følger de eksisterende regler. `FEEDBACK.data.opponentAnswers` indeholder holdnummeret for hver af de øvrige spilleres svar.

```json
{"type":"QUESTION","data":{"teamNumber":1,"teamName":"Nord"}}
```

```json
{"type":"FEEDBACK","data":{"opponentAnswers":[{"name":"Bo","answerId":12,"teamNumber":1},{"name":"Liv","answerId":13,"teamNumber":2}]}}
```

Ved gentilslutning eller `SYNC` kommer en `STATE`-besked. `data.room` indeholder `teamCount` og `teamNames`. For `data.type = "QUESTION"` ligger eget hold i `data.data`, sammen med den oprindelige tidsfrist, eventuelt registreret svar og eventuel feedback.

## Mellemstilling og slutstilling

`LEADERBOARD` og `QUIZ_FINISHED` bruger samme `rows`. For hvert spørgsmål får holdet gennemsnittet af alle medlemmernes individuelle point. Forkerte og manglende svar giver 0. Holdstørrelsen ligger fast fra spilstart. Serveren kan derfor beregne den samlede score ved at dividere summen af medlemmernes samlede point med holdstørrelsen. Først ved opgørelsen af stillingen afrundes til nærmeste hele point, med halve point rundet op.

Hold med samme afrundede score deler placering. Medlemmer er sorteret efter faldende point og derefter navn. Et accepteret svar tæller én gang, også ved afgang inden rundens afslutning. Udtrådte medlemmer beholder deres point og tæller fortsat med i holdstørrelsen. Et hold uden aktive spillere forbliver i stillingen.

```json
{
  "type": "QUIZ_FINISHED",
  "data": {
    "rows": [
      {"name":"Nord","teamNumber":1,"score":2200,"rank":1,"avatarId":null,"members":[
        {"name":"Ida","score":3000,"avatarId":null,"leftGame":false},
        {"name":"Bo","score":1400,"avatarId":null,"leftGame":true}
      ]},
      {"name":"Syd","teamNumber":2,"score":2100,"rank":2,"avatarId":null,"members":[
        {"name":"Liv","score":2100,"avatarId":null,"leftGame":false}
      ]}
    ]
  }
}
```

## Omkamp

`REPLAY` opretter en ny session med samme holdantal og holdnavne. Værten modtager et forslag i `REPLAY_CONFIGURATION.data.room.previousTeams` og ved synkronisering i `STATE.data.room.previousTeams`. Nøglerne er de **nye** deltager-ID'er som JSON-tekst, værdierne er tidligere holdnumre. Forslaget er kun tilgængeligt for værten og ryddes ved værtsskifte inden start.

```json
{"type":"REPLAY_CONFIGURATION","data":{"room":{"teamCount":2,"teamNames":["Nord","Syd"],"previousTeams":{"51":1,"52":2}}}}
```

`REPLAY_CONFIGURE` kan udelade `teamCount`. Et ændret antal afvises. Ved `REPLAY_START_CONFIRM` kan værten vente eller sende `START_WITHOUT_PENDING` med samme JSON-format som ved start. Medtag kun spillere, der deltager i omkampen. Tjek `pendingNames` i `REPLAY_LOBBY`. Den endelige fordeling skal stadig omfatte alle hold.

```text
START_WITHOUT_PENDING:{"teams":[{"number":1,"name":"Nord","participantIds":[51]},{"number":2,"name":"Syd","participantIds":[52]}]}
```
