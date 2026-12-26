# Quiz

## Vision

This project is a quiz application with a Java backend. Players can answer questions in singleplayer mode or join a multiplayer room and play together.

The Java backend provides the REST API and WebSocket endpoint for the responsive React frontend. The goal is a maintainable application that demonstrates sound software engineering and security practices without unnecessary complexity.

## Links

- **Source code:** https://github.com/ErosiaBjerrum/Quiz
- **Deployed backend API:** https://quiz.bybjerrum.dk
- **React frontend:** The separate `quiz-frontend` repository
- **Portfolio website:** Not yet available

## Architecture

### System Overview

The backend uses a layered structure:

- **Routes** define the REST endpoints.
- **Controllers** receive requests and return responses.
- **Services** handle the quiz rules, question imports and multiplayer logic.
- **DAOs** read and write data using JPA/Hibernate.
- **Entities** represent the data stored in PostgreSQL.
- **DTOs** control which data is sent to and from the API.

The project uses Java, Maven, Javalin, JPA/Hibernate, PostgreSQL, Jackson, JWT and WebSockets. Tests use JUnit 5, Rest Assured and Testcontainers.

React is the application's browser interface. It runs separately from the Java API.

### Architecture Diagram

```text
Browser / API client
       |
       +-- REST --> Routes --> Controllers --> Services --> DAOs --> PostgreSQL
       |
       +-- WebSocket --> QuizWebSocketController --> QuizService
```

### Key Design Decisions

**Separate layers**

I use separate controllers, services and DAOs. This keeps HTTP handling, quiz logic and database access separate.

**Question imports**

Administrators create Danish questions or import JSON from the BornQuiz administration page. The backend validates every draft and repeats duplicate checks inside the import transaction. [Import format](../quiz-frontend/QUESTION-IMPORT-FORMAT.md)

The admin UI posts the raw JSON array to `/admin/questions/import/preview?importId=<uuid>`. Jackson processes one row at a time. The limit is 500 questions, 64 MiB total and 8 MiB excluding image data. The optional `image` object contains `mimeType` and raw standard Base64 in `data`. Older PNG/JPEG data URLs are accepted. Static WebP images (2 MiB, 2048 pixels per side, 4 million pixels) are decoded with TwelveMonkeys and stored unchanged. JPEG and PNG retain the 15 MiB, 16,000 pixels per side and 48 megapixel input limits.

Preview rows contain small thumbnails and private image references. Send the edited drafts back with the same `importId` and `recheck=true` to revalidate. Post the selected drafts to `/admin/questions/import?importId=<uuid>` to commit. A direct POST without an ID also accepts a raw import file. The duplicate key combines normalized question text with SHA-256 of the bytes to be stored, including for manual edits. Current inactive questions participate. All selected rows commit or roll back together.

Run a single backend instance with a private, writable `java.io.tmpdir/bornquiz-imports` on disk. Up to eight previews can remain open with a staging limit of 128 MiB each. Processing is serialized. Completed and cancelled images are removed immediately. Unselected images remain available for correction. Unused previews expire after 30 minutes and startup clears abandoned files. Allow the request size and processing time through the reverse proxy. No schema migration is required for image import.

**Multiplayer**

Multiplayer uses WebSockets to send questions, results and room updates to connected players. Players join using a four-digit room code, and each participant gets a token. The host controls when the quiz starts and moves to the next question. Each question has a 30-second timer.

**Authentication**

Registration signs the user in immediately. Email addresses are trimmed and lowercased before lookup and have a database uniqueness constraint. Passwords are hashed with BCrypt and rejected if their UTF-8 encoding exceeds 72 bytes. The backend tracks up to five failed attempts in a rolling 15-minute window for each client address and normalized email pair. This limit is temporary and lives in the Java process.

BornQuiz issues a 15-minute HMAC-SHA256 access JWT tied to a server-side session. React holds the JWT in memory. An HttpOnly refresh cookie lets the browser restore a session at startup or renew it before quiz setup when the JWT is about to expire. A 401 from quiz setup also triggers one renewal attempt. Renewal rotates the refresh secret and slides the 30-day inactivity deadline up to the 90-day absolute limit. PostgreSQL stores the token hash. Logout removes the current session and invalidates its access JWTs immediately. The same session service can later issue a BornQuiz session after Google authentication.

Quiz setup accepts an optional access JWT. For signed-in players the backend reads the display name from the account. Multiplayer appends a numbered suffix when that name is already in use, with a limit of 15 characters. Guests still submit their own names. Quiz participation keeps its separate participant tokens.

**Role-based access control**

Registered accounts have either the `USER` or `ADMIN` role. New accounts receive `USER` by default, and registration requests cannot assign administrator privileges. An authorized database operator assigns the role to a known account. Every administrative endpoint checks the active session and the account's current role. Missing or invalid authentication receives 401. Authenticated non-administrators receive 403.

**Secret management**

For local development, secrets are stored in a Git-ignored `.env` file. The repository includes an `.env.example` template without secret values. Development and production use separate signing keys. The backend refuses to start if `JWT_SECRET` is missing or blank. Secrets must never be committed to Git or included in frontend code.

**Error handling**

The API uses HTTP status codes such as 400 for invalid input, 401 for missing or invalid authentication, 403 for insufficient permissions and 404 when a resource is not found.

## Data Model

### ERD

The main relationships are shown below.

![ER Diagram](docs/erd.png)


### Important Entities

- **Question:** The question text, difficulty, category and possible answers.
- **Answer:** An answer option and a flag showing whether it is correct.
- **Category:** Groups questions by topic.
- **QuizSession:** Stores the selected questions, current question index, quiz phase and optional multiplayer room code.
- **Contestant:** A player name.
- **ContestantQuizSession:** Connects players to a quiz session and stores their score, answer status and participant token.
- **User:** An internal account ID, unique normalized email, display name, creation date, role, optional BCrypt password hash and optional unique Google subject.
- **RefreshSession:** A browser session linked to the account, with a UUID, SHA-256 hash of the current refresh secret, creation time and expiration time.


## API Documentation

The backend runs on port `7070` by default for local development. The production frontend is configured to call `https://quizapi.bybjerrum.dk` and `wss://quizapi.bybjerrum.dk`.


| Method | Endpoint | Purpose |
|---|---|---|
| GET | `/questions` | Get stored questions |
| GET | `/questions/images/{id}` | Serve a stored quiz illustration |
| GET | `/admin/categories`, `/admin/questions` | List categories and read a filtered page with answer keys as administrator |
| POST | `/admin/categories`, `/admin/questions` | Create a category or question as administrator |
| PUT | `/admin/questions/{id}` | Save an edited version as administrator |
| PATCH | `/admin/questions/{id}/difficulty`, `/admin/questions/{id}/active` | Step difficulty or change availability as administrator |
| POST | `/admin/questions/import/preview`, `/admin/questions/import` | Validate a JSON batch or commit the selected questions as administrator |
| GET | `/admin/questions/import/{importId}/images/{ref}`, `/admin/questions/import/{importId}/progress` | Fetch one preview image or read progress for the current administrator |
| DELETE | `/admin/questions/import/{importId}` | Discard the current administrator's preview |
| GET | `/categories` | List the categories available for quiz setup |
| POST | `/quizzes` | Start a singleplayer quiz |
| GET | `/quizzes/{sessionId}/question` | Get the current singleplayer question |
| POST | `/quizzes/{sessionId}/answer` | Submit a singleplayer answer |
| GET | `/quizzes/{sessionId}/status` | Get singleplayer score and quiz status |
| POST | `/quizzes/rooms` | Create a multiplayer room |
| POST | `/quizzes/rooms/join` | Join a multiplayer room |
| GET | `/quizzes/rooms/{sessionId}/participants` | Get the room's players |
| POST | `/auth/register` | Accepts `email`, `displayName`, `password` and `passwordConfirmation`. Returns 201 with `{ user, token }` and a refresh cookie. |
| POST | `/auth/login` | Accepts `email` and `password`. Returns 200 with `{ user, token }` and a refresh cookie. |
| POST | `/auth/google/challenge` | Returns 200 with `{ nonce }` and sets a short-lived HttpOnly browser cookie scoped to `/auth/google`. |
| POST | `/auth/google` | Accepts `{ credential }` from the Google Identity Services callback. Returns 200 with a BornQuiz session for a known Google subject, or 202 with `{ registrationId }` for a new subject. |
| POST | `/auth/google/register` | Accepts `{ registrationId, displayName }`. Returns 201 with a BornQuiz session after validating the display name and creating the verified user's account. |
| POST | `/auth/refresh` | Accepts the refresh cookie. Returns 200 with `{ user, token }` and a rotated cookie, or 401 for an invalid session. |
| POST | `/auth/logout` | Revokes the session identified by the cookie, clears the cookie and returns 204. |
| GET | `/auth/me` | Requires an active bearer access token and returns `{ id, email, displayName, createdAt, loginMethod }`. |
| PATCH | `/auth/me` | Accepts `displayName`, `avatarId`, or both. Validates the trimmed name (1–15 Unicode code points) and avatar ID (`avatar-01`–`avatar-36`, or `null` to remove it). Omitted fields retain their current values. Returns the updated profile with 200 or 400 for invalid input. |
| DELETE | `/auth/me` | Permanently deletes the authenticated account and all its refresh sessions in one transaction. Returns 204 and clears the browser's refresh cookie when it belongs to that account. |

Send `X-BornQuiz-Auth: 1` on auth POSTs. Browser calls use `credentials: "include"`. The backend accepts only the configured frontend origin when an Origin header is present. The host-only refresh cookie uses `Path=/auth`, `HttpOnly`, `SameSite=Strict` and a persistent `Max-Age`. The deployed cookies also use `Secure`. Local development uses `http://localhost:5173` and `http://localhost:7070`. Production uses `https://quiz.bybjerrum.dk` with the HTTPS API on the same site. The POST header and exact CORS origin protect cookie endpoints from cross-site requests.

The `user` object returned by registration, login and refresh includes the same profile fields as `GET /auth/me`. `createdAt` is an ISO 8601 UTC timestamp. `loginMethod` is `email` or `google`. Profile mutations require an active bearer token, `X-BornQuiz-Auth: 1` and an allowed browser origin. The authenticated identity determines which account is affected. Requests with missing or invalid access credentials return 401 when the request headers are allowed.

Google login uses Google's `GoogleIdTokenVerifier` from `google-api-client` to validate the signature, issuer, audience and token lifetime. BornQuiz requires a verified email, a Google subject, and a one-time nonce bound to the browser cookie. An unused challenge or registration ticket expires after ten minutes. The tickets live in memory in the Javalin instance. A restart during sign-in requires starting the Google flow again. Invalid or expired credentials and tickets return 401, an invalid display name returns 400, an account conflict returns 409 and an unavailable Google login returns 503.

Google ID tokens may have an issuance time up to 30 seconds ahead of the server clock. Expiration takes effect at the token's expiry time.

The backend looks up returning Google users by the verified `sub` claim. New accounts use the verified, normalized email and the display name supplied in the registration step, with the USER role and an empty password hash. Email conflicts leave the existing account intact. For addresses hosted by a third party, Google's email verification can reflect a previous ownership check. Signing out of BornQuiz and deleting a BornQuiz account affect BornQuiz sessions and data. See [Google's server verification guide](https://developers.google.com/identity/gsi/web/guides/verify-google-id-token) and [JavaScript API reference](https://developers.google.com/identity/gsi/web/reference/js-reference).

Account deletion uses the existing authenticated session and a separate confirmation in the browser. In one transaction it revokes all login and refresh sessions, deletes personal question history, anonymizes linked participations, clears their account links and removes the account. PostgreSQL cascades the account deletion to its presentation receipts.

Each linked participation takes the first available name in the series `Anonym 1`, `Anonym 2` and so on. Names are compared case-insensitively within the quiz. The server keeps participant tokens, host rights, answers and scores. Existing connections can finish their quiz, and later standings use the anonymous name. Records without an account link are left as they were, including results from before 6D.

Singleplayer question, answer and status requests and the multiplayer participant list require the `X-Quiz-Token` header. Use the private participation token returned when the player starts or joins a quiz. Room codes let players join the lobby.

Answer IDs are numeric references for the current round. Send an ID from the question the server provided and match feedback against that same list. Its display order can change on a fresh GET. The public question catalog uses its own references. Neither response exposes the database IDs of the answers.

### Multiplayer WebSocket

The room join response contains `sessionId`, `roomCode` and `participantToken`. Connect to `/ws/quiz/{sessionId}` and send `AUTH:<participantToken>` as the first text message. The server validates the participant before sending `READY` and any room updates. React uses this socket for the lobby roster and question count.

The three setup endpoints (`POST /quizzes`, `POST /quizzes/rooms` and `POST /quizzes/rooms/join`) return JSON for rejected requests, with `status`, `code` and `msg`. Clients can use the stable codes `INVALID_REQUEST`, `NOT_ENOUGH_QUESTIONS`, `INVALID_PLAYER_NAME`, `ROOM_NOT_FOUND`, `ROOM_ALREADY_STARTED`, `PLAYER_NAME_TAKEN`, `ACCOUNT_ALREADY_IN_ROOM` and `ROOM_FULL` to choose their own error messages. If all four-digit codes are reserved by active rooms, room creation returns HTTP 503 with `NO_ROOM_CODE_AVAILABLE`. Reassigning a finished room's code preserves its session, players and scores.

The backend binds signed-in players to the account authenticated by the access token. A registered account may occupy one place per quiz session, including the host's place. A new admission for an existing account returns HTTP 409 with `ACCOUNT_ALREADY_IN_ROOM`. A join ticket expires after 30 seconds. Once the host starts the countdown, the room stops admitting new players. Previously admitted players authenticate with the original participant token during their reconnect grace period. A valid replacement connection closes the previous socket with code 4001 and reason `CONNECTION_REPLACED`.

Every server message is a JSON object with `type` and `data`:

```json
{"type":"READY","data":{"participants":["Vært","Gæst"],"canStart":true}}
```

| Type | Data |
|---|---|
| `READY`, `PARTICIPANTS_UPDATED` | `participants` with the host first, and `canStart` for the room |
| `STATE` | Own current `room` credentials, game `type` and `data`, and `presence`. The snapshot includes the original question deadline and own registered option where applicable. |
| `PRESENCE` | Own host status, server time, host reconnect deadline where applicable, disconnected names for the host, host change and available continuation choices |
| `CLOCK`, `COUNTDOWN` | `serverTime` in Unix milliseconds, or `seconds` remaining, respectively |
| `QUESTION` | `question` (including `basePoints`), `progress: { current, total }`, `presentation`, and `serverTime`, `answerStart` and `deadline` in Unix milliseconds |
| `ANSWER_RECEIVED` | `answerId` of the accepted answer. Only the player who sent the accepted answer receives this event |
| `FEEDBACK` | `correctAnswerId`, the player's own `correct` flag, and `nextAction` (`NEXT_QUESTION`, `SHOW_LEADERBOARD` or `SHOW_RESULT`). Sent after the question ends |
| `LEADERBOARD` | `progress` and ranked `rows` |
| `QUIZ_FINISHED` | Ranked `rows` |
| `LEFT` | Acknowledgement of explicit departure |
| `ERROR` | `message` explaining why a command was rejected |

Client commands remain plain text. Use `SYNC` to obtain the authoritative snapshot and synchronize time, `START` to start the countdown, `ANSWER:<answerId>` to answer, `NEXT` from feedback and `CONTINUE` from the leaderboard. The server validates the host role and game phase. `LEAVE` explicitly ends a participation. A lost socket instead reserves the participation for 60 seconds after detection. The active round retains its original deadline. If the host's grace period expires or the host explicitly leaves, the earliest joined connected player automatically becomes host, regardless of earlier host roles. A former host can return as a regular player after the transfer while the quiz is active. A sole remaining player can send `SOLO_CONTINUE` or `SOLO_END`. `SESSION_ACK` confirms that the client has received the current participation credentials after a replay transition.

The host can open the leaderboard after every fifth question before the last one. After the last question, the host opens the final result. The server sends standings when the respective screen opens. Each row has `name`, `score` and `rank`. Equal scores share a rank, for example 1, 2, 2, 3.

### Example: Start a quiz

`POST /quizzes` and `POST /quizzes/rooms` accept `difficulties` and `categoryIds` as arrays. Supply at least one array and select at least one value in every supplied array. An omitted or null array leaves that dimension unfiltered. The old `difficulty` and `categoryId` fields return HTTP 400. React sends both arrays. Find valid category IDs with `GET /categories`. The server balances the selection across the matching categories and difficulty levels.

`POST /quizzes`

```json
{
  "username": "Player1",
  "numberOfQuestions": 5,
  "difficulties": ["EASY", "MEDIUM"],
  "categoryIds": [1]
}
```

Response: `201 Created`

```json
{
  "sessionId": 1,
  "participantToken": "<participantToken>",
  "round": {
    "question": {
      "id": 7,
      "text": "Hvad er Danmarks hovedstad?",
      "difficulty": "EASY",
      "basePoints": 1000,
      "answers": [{"id": 4503599627370497, "text": "København"}, {"id": 4503599627370529, "text": "Aarhus"}]
    },
    "progress": {"current": 1, "total": 5},
    "serverTime": 1798286400000,
    "answerStart": 1798286400000,
    "deadline": 1798286430000
  }
}
```

`GET /quizzes/{sessionId}/question` starts the current singleplayer round on first delivery and returns the same shape as the round above. The times are Unix milliseconds. Reading the same round again returns its original start and deadline.

`basePoints` is the maximum for the question's difficulty. In both game modes the server calculates the time bonus for correct answers with `Math.round(basePoints * (1 - elapsedMillis / 60000.0))`. The answer window lasts 30 seconds. Incorrect, missing and late answers earn zero points.

### Example: Submit an answer

`POST /quizzes/1/answer` with `X-Quiz-Token: <participantToken>`

```json
{
  "answerId": 4503599627370497,
  "round": 1
}
```

Submit the round number with `answerId: null` when the timer expires. The server verifies that the round is current and the deadline has passed before returning timeout feedback. The response includes `correct`, `timedOut`, `correctAnswer`, `correctAnswerId`, `pointsEarned`, `totalScore` and `finished`.

React shows feedback and requests the next question when the player continues. On the final round, `finished` is true and `maxScore` is the maximum score for the quiz.

## User Stories

- As a player, I want to choose a quiz difficulty and number of questions.
- As a player, I want to answer questions and see my score.
- As a player, I want to create a multiplayer room and invite other players using a room code.
- As a player, I want to see the questions and results at the same time as the other players.
- As a registered user, I want to log in and receive a token.
- As an administrator, I want to import more questions.

## Running the Project

### Prerequisites

- Java (compatible with the version configured in `pom.xml`)
- Maven
- PostgreSQL
- Docker (required for integration tests, and optionally for running PostgreSQL locally)
- IntelliJ IDEA (recommended for local backend development)

### Database setup

Start a local PostgreSQL database named `quiz` on port `5432`. The current local defaults in `HibernateConfig` are username `postgres` and password `postgres`. These are development-only credentials and must not be used in production.

### Environment configuration

The application requires a JWT signing secret. Java reads it from the process environment using `System.getenv("JWT_SECRET")`.

1. Copy `.env.example` to `.env` in the project root (next to `pom.xml`).
2. Generate a cryptographically secure random key with at least 256 bits of entropy. On Windows, run the following PowerShell commands from the project root:

   ```powershell
   $bytes = New-Object byte[] 32
   $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
   $rng.GetBytes($bytes)
   $rng.Dispose()
   "JWT_SECRET=$([Convert]::ToBase64String($bytes))" | Set-Content -Encoding ascii .env
   ```

   This writes the generated key directly to `.env`. Run this command only for initial setup or intentional key rotation, as it overwrites the file. Rotating the signing key invalidates existing JWTs.

3. In IntelliJ, select the shared `Main` run configuration, which references `$PROJECT_DIR$/.env`. If necessary, verify the file reference under **Run → Edit Configurations**.

The `.env` file is excluded from version control and must be created separately in each local development environment. The `.env.example` template is committed to the repository. Java does not load `.env` files directly; IntelliJ supplies the variables to the Java process. When running outside IntelliJ, provide the variables through the runtime environment instead.

For Google sign-in, set `GOOGLE_CLIENT_ID` in the same backend environment. Use the same public Web client ID as the frontend's `VITE_GOOGLE_CLIENT_ID`. A missing backend value disables Google sign-in. The popup callback uses the public ID and Google ID tokens.

### Start the backend

Run the shared `Main` configuration in IntelliJ. Javalin starts on port `7070`. In the separate `quiz-frontend` project, run `npm ci` when installing dependencies and `npm run dev` to open BornQuiz on port `5173`.

To check the local API and database connection, request `http://localhost:7070/categories`. The API returns HTTP 404 at its root path.

When starting with an empty database, add questions before playing a quiz.

1. Register a user through `POST /auth/register`.
2. Verify the account through its authenticated response. As an authorized operator, grant the role to that account in the local database using its exact normalized email:

   ```sql
   UPDATE app_users SET role = 'ADMIN' WHERE email = 'your-admin@example.test';
   ```

3. Log in through `POST /auth/login` to obtain a JWT.
4. Verify the token through `GET /auth/me` using the `Authorization: Bearer <token>` header.
5. Sign in to BornQuiz and open **Administration**. Create questions or import a [JSON file](../quiz-frontend/QUESTION-IMPORT-FORMAT.md).

Use `security.http` for local authentication examples. Replace placeholders only when running requests and keep real passwords and JWTs out of commits.

### Run the tests

```bash
mvn test
```

The integration tests use Testcontainers, so Docker must be running. In IntelliJ, the suite can also be run through **Maven → Lifecycle → test**.

The 6A integration tests use a controlled clock for access-token expiry, refresh rotation, inactivity and absolute session expiry. Existing question import tests exercise authorization with the session-bound access tokens.

## Deployment

The backend is deployed on a DigitalOcean server using Docker Compose. Caddy serves the public HTTPS endpoint and forwards API traffic to the Javalin container. PostgreSQL and the backend container are not directly exposed through published host ports. The deployed login limiter relies on Caddy supplying a trustworthy `X-Forwarded-For` and on direct backend access remaining closed.

GitHub Actions builds and publishes the backend Docker image to Docker Hub. Watchtower checks for updated images every five minutes and recreates the backend container when a new image is available. The `quiz-frontend` repository builds and deploys the React site through its own workflow.

For a local API and database check, `GET /categories` should return HTTP 200. The root path returns HTTP 404. The Dockerfile and repository workflows contain no check against the root path. Verify the server-side Docker Compose, proxy and any external monitors before deployment.

The backend supports production database configuration through the following environment variables:

| Variable | Purpose |
|---|---|
| `DEPLOYED` | Selects the deployed configuration when present |
| `DB_NAME` | Database name |
| `DB_USERNAME` | Database username |
| `DB_PASSWORD` | Database password |
| `CONNECTION_STR` | JDBC connection URL prefix (the application appends `DB_NAME`) |
| `JWT_SECRET` | JWT signing and verification key, also used to derive stable answer references for each round |

Production uses separate database credentials and a separate, securely generated JWT secret. Production secrets are provided through the server-side `.env` file and Docker Compose. The database is stored on a persistent volume.

For current deployments, follow the [Flyway migration and baseline guide](docs/FLYWAY.md). Flyway runs before Hibernate using the existing database connection. Existing databases require an explicitly verified baseline before their first Flyway-managed startup.

The historical 6D question-history and presentation-receipt scripts are now Flyway migrations V3 and V4. Old 6C participations have no account link, and their rooms have no saved full filter lists. The receipt migration preserves the aggregate history and removes the old marker. For a migrated quiz, it carries forward the previous deduplication boundary by setting every bit up to that marker. Exact gaps in those older quizzes cannot be inferred from aggregate history.

The receipt table stores one 20-bit round mask per account and quiz. Keep it while the participant token can submit receipts, including delayed receipts after a round or the end of a quiz. Current singleplayer tokens have no server-side expiry. An age-based purge requires a matching server-side receipt expiry rule to avoid counting old rounds twice. The quiz ID is a logical key so history writes take no lock on a gameplay row.

Run [receipt cleanup](docs/prune-question-presentation-receipts.sql) during planned maintenance, after stopping receipt intake, draining the history queues and stopping all backends. It removes orphaned receipt rows and rows for started multiplayer rooms. Those rooms cannot be rejoined after a backend restart. Rows for retained singleplayer quizzes remain available to deduplicate delayed requests. The cleanup leaves quiz results and aggregate history intact.

History writes and new participations require a shared lock on a live account. Deletion takes an exclusive account lock, so earlier history writes are deleted and later writes skip the missing account. Unused join tickets for the account are rejected when redeemed. Deletion locks affected quizzes in ascending ID order, using the same quiz row lock as admission and multiplayer start. Multiplayer gameplay reads the managed participation under that room lock before applying score and answer changes.

### Room cleanup and shutdown

A new lobby allows 30 seconds for its host to authenticate over WebSocket. A join ticket admits a guest only while the host has an open connection. Established sockets receive pings every five seconds and are checked every two seconds for 15 seconds of incoming inactivity. The scheduler checks reconnect deadlines every second, and checks expired initial lobbies and failed closures every five seconds. Rooms without active or reserved participations are closed. Active reconnect state is held in server memory and is cleared when the room closes. The backend closes unfinished multiplayer rooms before it starts accepting traffic. These rules assume one backend instance per database. Stop the old backend before starting its replacement.

Room closure preserves participation records, scores and question history. When a guest leaves or quiz start removes a disconnected participation, the same transaction deletes its contestant row if no participation or host relation references it. A separate [cleanup script](docs/prune-unreferenced-contestants.sql) is available for pre-existing orphaned rows. Rehearse it on an isolated copy with a backup and stop all writers before a separately approved maintenance run. Application startup does not run that script.

Normal shutdown closes the server, stops the quiz scheduler and gives the question history queue up to two seconds to drain. If a database failure outlasts the shutdown window, the next startup closes any remaining active multiplayer rooms.

Before deployment, decide how long to retain participant tokens and expired refresh sessions. Keep the receipt lifetime aligned with the period in which delayed presentations are accepted, especially for singleplayer tokens. Rehearse any purge with the result and history retention rules. Once rollout and rollback procedures guarantee that no legacy lobbies can start, the fallback for lobbies with saved questions can be removed with approval.

Verify the two production origins, cookie attributes, credentialed CORS, the forwarded client address and refresh-cookie behavior through Caddy before releasing. Coordinate the database transition with image deployment because the existing backend and frontend use the old account contract. Old access tokens lack a session ID and require a new login. Expired sessions are rejected immediately. Operational cleanup of expired rows remains a database maintenance task.

Question administration is Flyway migration V5. Existing questions become active without images and retain their ids and relations when that migration is applied. Use the [Flyway guide](docs/FLYWAY.md) for the current rollout procedure.
