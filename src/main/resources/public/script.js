
const API = "/quizzes";

// HTML-elementer
const startScreen = document.getElementById("start-screen");
const quizScreen = document.getElementById("quiz-screen");
const resultScreen = document.getElementById("result-screen");
const lobbyScreen = document.getElementById("lobby-screen");
const countdownScreen = document.getElementById("countdown-screen");
const leaderboardScreen = document.getElementById("leaderboard-screen");
const interruptedScreen = document.getElementById("interrupted-screen");
const startButton = document.getElementById("start-button");
const createRoomButton = document.getElementById("create-room-button");
const joinRoomButton = document.getElementById("join-room-button");
const nextButton = document.getElementById("next-button");
const restartButton = document.getElementById("restart-button");

const errorMessage = document.getElementById("error-message");

// Quizens aktuelle tilstand
let sessionId = null;
let participantToken = null;
let multiplayerSocket = null;
let isHost = false;
let answeredQuestions = 0;
let totalQuestions = 0;

// Vis kun den ønskede skærm
function showScreen(screen) {
    startScreen.hidden = screen !== startScreen;
    quizScreen.hidden = screen !== quizScreen;
    resultScreen.hidden = screen !== resultScreen;
    lobbyScreen.hidden = screen !== lobbyScreen;
    countdownScreen.hidden = screen !== countdownScreen;
    leaderboardScreen.hidden = screen !== leaderboardScreen;
    interruptedScreen.hidden = screen !== interruptedScreen;
    document.getElementById("score-display").hidden = Boolean(multiplayerSocket);
    errorMessage.textContent = "";
}

// Send en request og læs svaret fra backenden
async function apiRequest(url, options = {}) {
    const response = await fetch(url, options);
    const text = await response.text();

    let data;
    try {
        data = text ? JSON.parse(text) : {};
    } catch {
        data = { msg: text };
    }

    if (!response.ok) {
        throw new Error(data.msg || `HTTP-fejl ${response.status}`);
    }

    return data;
}

// Vis fejl på siden
function showError(error) {
    errorMessage.textContent = error.message;
}

function quizHeaders() {
    return { "X-Quiz-Token": participantToken };
}

async function createMultiplayerRoom() {
    const username = document.getElementById("username").value.trim();
    const numberOfQuestions = Number(document.getElementById("question-count").value);
    const difficulty = document.getElementById("difficulty").value || null;

    if (!username || [...username].length > 15) {
        errorMessage.textContent = "Spillernavnet skal være mellem 1 og 15 tegn.";
        return;
    }

    try {
        const result = await apiRequest("/quizzes/rooms", {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify({
                username,
                numberOfQuestions,
                difficulty,
                categoryId: null
            })
        });

        sessionId = result.sessionId;
        participantToken = result.participantToken;
        isHost = true;

        answeredQuestions = 0;
        totalQuestions = numberOfQuestions;

        document.getElementById("room-code").textContent = result.roomCode;
        document.getElementById("start-multiplayer-button").hidden = false;

        showScreen(lobbyScreen);
        connectMultiplayerSocket();

    } catch (error) {
        showError(error);
    }
}

async function joinMultiplayerRoom() {
    const username = document.getElementById("username").value.trim();
    const roomCode = document.getElementById("join-code").value.trim();

    if (!username || [...username].length > 15) {
        errorMessage.textContent = "Spillernavnet skal være mellem 1 og 15 tegn.";
        return;
    }
    if (!roomCode) {
        errorMessage.textContent = "Udfyld rumkoden.";
        return;
    }

    try {
        const result = await apiRequest("/quizzes/rooms/join", {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify({ username, roomCode })
        });

        sessionId = result.sessionId;
        participantToken = result.participantToken;
        isHost = false;
        answeredQuestions = 0;
        totalQuestions = result.totalQuestions;

        document.getElementById("join-fields").hidden = true;
        document.getElementById("room-code").parentElement.hidden = false;
        document.getElementById("room-code").textContent = result.roomCode;
        connectMultiplayerSocket();

    } catch (error) {
        showError(error);
    }
}

async function updateParticipantList() {
    if (!sessionId) return;

    try {
        const participants = await apiRequest(
            `/quizzes/rooms/${sessionId}/participants`,
            { headers: quizHeaders() }
        );

        const list = document.getElementById("participant-list");
        list.replaceChildren();

        for (const name of participants) {
            const item = document.createElement("li");
            item.textContent = name;
            list.appendChild(item);
        }

    } catch (error) {
        showError(error);
    }
}

let quizTimerInterval = null;

function startQuizTimer(endTime) {
    clearInterval(quizTimerInterval);


    const timerDisplay = document.getElementById("quiz-timer");
    timerDisplay.hidden = false;
    timerDisplay.style.display = "";

    function updateTimer() {
        const secondsLeft = Math.max(0, Math.ceil((endTime - performance.now()) / 1000));

        timerDisplay.textContent = `Tid tilbage: ${secondsLeft} sekunder`;

        if (secondsLeft <= 0) {
            clearInterval(quizTimerInterval);
        }
    }

    quizTimerInterval = setInterval(updateTimer, 100);
    updateTimer();
}

function connectMultiplayerSocket() {
    const protocol = window.location.protocol === "https:" ? "wss:" : "ws:";
    const roomToken = participantToken;
    const socket = new WebSocket(`${protocol}//${window.location.host}/ws/quiz/${sessionId}`);
    multiplayerSocket?.close();
    multiplayerSocket = socket;
    const startMultiplayerButton = document.getElementById("start-multiplayer-button");
    startMultiplayerButton.disabled = true;
    let clockRequestedAt;
    let serverClockOffset;

    socket.onopen = () => {
        if (socket === multiplayerSocket) socket.send(`AUTH:${roomToken}`);
    };
    socket.onclose = () => {
        if (socket !== multiplayerSocket || !resultScreen.hidden) return;
        interruptMultiplayerQuiz("Forbindelsen til quizzen er afbrudt.");
    };
    socket.onmessage = event => {
        if (socket !== multiplayerSocket) return;
        if (event.data === "READY") {
            clockRequestedAt = performance.now();
            socket.send("CLOCK");
            startMultiplayerButton.disabled = false;
            updateParticipantList();
            return;
        }
        if (event.data.startsWith("CLOCK:")) {
            const serverTime = Number(event.data.slice("CLOCK:".length));
            serverClockOffset = serverTime - (clockRequestedAt + performance.now()) / 2;
            return;
        }
        if (event.data.startsWith("COUNTDOWN:")) {
            const digit = document.createElement("span");
            digit.textContent = event.data.slice("COUNTDOWN:".length);
            showScreen(countdownScreen);
            countdownScreen.replaceChildren(digit);
            return;
        }
        if (event.data === "HOST_LEFT") {
            interruptMultiplayerQuiz("Værten har forladt quizzen.");
            return;
        }
        if (event.data === "NOT_ENOUGH_PLAYERS") {
            interruptMultiplayerQuiz("Der er ikke længere nok spillere til at fortsætte quizzen");
            return;
        }
        if (event.data.startsWith("LEADERBOARD:")) {
            const { questions, scores } = JSON.parse(event.data.slice("LEADERBOARD:".length));
            document.getElementById("leaderboard-scores").replaceChildren(...rankScores(scores).map(({ name, score, rank }) => {
                const entry = document.createElement("li");
                entry.value = rank;
                entry.textContent = `${name}: ${score.toLocaleString("da-DK")} point`;
                return entry;
            }));
            document.getElementById("leaderboard-caption").textContent = `Stilling efter ${questions}/${totalQuestions} spørgsmål`;
            document.getElementById("continue-multiplayer-button").hidden = !isHost;
            document.getElementById("leaderboard-waiting").hidden = isHost;
            showScreen(leaderboardScreen);
            return;
        }
        if (event.data.startsWith("QUIZ_FINISHED:")) {
            const scores = JSON.parse(event.data.slice("QUIZ_FINISHED:".length));
            document.getElementById("final-score").textContent = rankScores(scores)
                .map(({ name, score, rank }) => `${rank}. ${name}: ${score.toLocaleString("da-DK")} point`)
                .join(" | ");

            showScreen(resultScreen);
            return;
        }
        if (event.data.startsWith("CORRECT_ANSWER:")) {
            clearInterval(quizTimerInterval);
            document.getElementById("quiz-timer").hidden = true;

            document.querySelectorAll("#answer-options button").forEach(button => {
                button.disabled = true;
            });

            const correctAnswer = event.data.substring("CORRECT_ANSWER:".length);

            document.getElementById("answer-feedback").textContent =
                "Korrekt svar: " + correctAnswer;
            document.getElementById("next-button").hidden = !isHost;
            document.getElementById("next-button").textContent = answeredQuestions === totalQuestions
                ? "Se resultatet"
                : answeredQuestions % 5 === 0 ? "Vis pointtavle" : "Næste spørgsmål";
            return;
        }
        if (event.data.startsWith("{")) {
            const question = JSON.parse(event.data);

            if (question.answers) {
                showScreen(quizScreen);

                updateQuestionNumber();
                answeredQuestions++;

                const clockOffset = serverClockOffset ?? (question.serverTime - performance.now());
                startQuizTimer(question.deadline - clockOffset);

                document.getElementById("question-text").textContent = question.text;

                const answerOptions = document.getElementById("answer-options");
                answerOptions.replaceChildren();

                for (const answer of question.answers) {
                    const button = document.createElement("button");
                    button.textContent = answer.text;
                    button.addEventListener("click", () => {
                        socket.send(`ANSWER:${answer.id}`);

                        answerOptions.querySelectorAll("button").forEach(btn => {
                            btn.disabled = true;
                        });

                        document.getElementById("answer-feedback").textContent =
                            "Svar registreret. Venter på de andre deltagere...";
                    });
                    answerOptions.appendChild(button);
                }
            }
        }

        if (event.data === "PARTICIPANTS_UPDATED") {
            updateParticipantList();
        }
    };
}

// Start en ny quiz
async function startQuiz() {
    const username = document.getElementById("username").value.trim();
    const numberOfQuestions =
        Number(document.getElementById("question-count").value);

    const difficulty =
        document.getElementById("difficulty").value || null;

    if (!username) {
        errorMessage.textContent = "Skriv dit navn først.";
        return;
    }

    startButton.disabled = true;
    errorMessage.textContent = "";

    try {
        const result = await apiRequest(API, {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify({
                username,
                numberOfQuestions,
                difficulty,
                categoryId: null
            })
        });

        sessionId = result.sessionId;
        participantToken = result.participantToken;
        answeredQuestions = 0;
        totalQuestions = numberOfQuestions;

        showScreen(quizScreen);
        document.getElementById("quiz-timer").style.display = "none";
        await loadQuestion();

    } catch (error) {
        showError(error);
    } finally {
        startButton.disabled = false;
    }
}

// Hent og vis det aktuelle spørgsmål
async function loadQuestion() {
    try {
        const question = await apiRequest(
            `${API}/${sessionId}/question`,
            { headers: quizHeaders() }
        );

        updateQuestionNumber();

        document.getElementById("question-text").textContent =
            question.text;

        const answersContainer =
            document.getElementById("answer-options");

        answersContainer.replaceChildren();

        document.getElementById("answer-feedback").textContent = "";
        document.getElementById("answer-feedback").className = "";
        nextButton.hidden = true;

        // Opret én knap for hver svarmulighed
        for (const answer of question.answers) {
            const button = document.createElement("button");
            button.textContent = answer.text;

            button.addEventListener("click", () => {
                submitAnswer(answer.id);
            });

            answersContainer.appendChild(button);
        }

    } catch (error) {
        showError(error);
    }
}

// Indsend spillerens svar
async function submitAnswer(answerId) {
    const buttons =
        document.querySelectorAll("#answer-options button");

    // Undgå dobbeltklik og flere svar på samme spørgsmål
    buttons.forEach(button => button.disabled = true);

    try {
        const result = await apiRequest(
            `${API}/${sessionId}/answer`,
            {
                method: "POST",
                headers: { "Content-Type": "application/json", ...quizHeaders() },
                body: JSON.stringify({ answerId })
            }
        );

        answeredQuestions++;

        const feedback =
            document.getElementById("answer-feedback");

        if (result.correct) {
            feedback.textContent =
                `Korrekt! +${result.pointsEarned} point.`;
            feedback.className = "correct";
        } else {
            feedback.textContent =
                `Forkert! Det rigtige svar er: ${result.correctAnswer}`;
            feedback.className = "incorrect";
        }

        document.getElementById("score-display").textContent =
            `Point: ${result.totalScore}`;

        nextButton.textContent =
            answeredQuestions >= totalQuestions
                ? "Se resultat"
                : "Næste spørgsmål";

        nextButton.hidden = false;

    } catch (error) {
        buttons.forEach(button => button.disabled = false);
        showError(error);
    }
}

// Gå videre eller afslut quizzen
async function nextQuestion() {
    nextButton.disabled = true;

    try {
        if (answeredQuestions >= totalQuestions) {
            await showResult();
        } else {
            await loadQuestion();
        }
    } finally {
        nextButton.disabled = false;
    }
}

// Hent slutresultatet
async function showResult() {
    try {
        const status = await apiRequest(
            `${API}/${sessionId}/status`,
            { headers: quizHeaders() }
        );

        document.getElementById("final-score").textContent =
            `${status.username}, du fik ${status.score} ud af ` +
            `${status.maxScore} mulige point!`;

        showScreen(resultScreen);

    } catch (error) {
        showError(error);
    }
}

function interruptMultiplayerQuiz(message) {
    restartQuiz();
    showScreen(interruptedScreen);
    document.getElementById("interruption-message").textContent = message;
}

// Start forfra uden at genindlæse siden
function restartQuiz() {
    if (multiplayerSocket) {
        multiplayerSocket.close();
        multiplayerSocket = null;
    }

    clearInterval(quizTimerInterval);
    sessionId = null;
    participantToken = null;
    answeredQuestions = 0;
    totalQuestions = 0;

    document.getElementById("score-display").textContent =
        "Point: 0";

    showScreen(startScreen);
}

function updateQuestionNumber() {
    document.getElementById("question-number").textContent =
        `Spørgsmål ${answeredQuestions + 1} af ${totalQuestions}`;
}

function rankScores(scores) {
    const players = Object.entries(scores).sort(([, first], [, second]) => second - first);
    const points = [...new Set(players.map(([, score]) => score))];
    return players.map(([name, score]) => ({ name, score, rank: points.indexOf(score) + 1 }));
}

// Tilknyt funktionerne til knapperne
startButton.addEventListener("click", startQuiz);
nextButton.addEventListener("click", () => {
    if (multiplayerSocket) {
        if (multiplayerSocket.readyState === WebSocket.OPEN) multiplayerSocket.send("NEXT");
    } else {
        nextQuestion();
    }
});

document.getElementById("continue-multiplayer-button").addEventListener("click", () => {
    if (multiplayerSocket?.readyState === WebSocket.OPEN) multiplayerSocket.send("CONTINUE");
});
restartButton.addEventListener("click", restartQuiz);
document.getElementById("interruption-home").addEventListener("click", restartQuiz);
createRoomButton.addEventListener("click", createMultiplayerRoom);
joinRoomButton.addEventListener("click", () => {
    showScreen(lobbyScreen);

    document.getElementById("participant-list").replaceChildren();

    document.getElementById("join-fields").hidden = false;
    document.getElementById("room-code").parentElement.hidden = true;
    document.getElementById("start-multiplayer-button").hidden = true;
});
document.getElementById("confirm-join-button")
    .addEventListener("click", joinMultiplayerRoom);
document.getElementById("start-multiplayer-button")
    .addEventListener("click", () => {
        if (multiplayerSocket?.readyState === WebSocket.OPEN) multiplayerSocket.send("START");
    });
