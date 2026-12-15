package bybjerrum.service;

import bybjerrum.dao.QuestionHistoryDAO;
import bybjerrum.dao.QuestionHistoryDAO.Presentation;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.time.Clock;
import java.time.Instant;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

@Slf4j
@RequiredArgsConstructor
public class QuestionPresentationService {
    private static final int QUEUE_CAPACITY = 1024;
    private final QuestionHistoryDAO history;
    private final Clock clock;
    private final ThreadPoolExecutor writer = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(QUEUE_CAPACITY), Thread.ofPlatform().daemon().name("question-history").factory());

    public void enqueue(Presentation presentation) {
        if (presentation == null) return;
        Instant seenAt = clock.instant();
        try {
            writer.execute(() -> {
                try {
                    history.recordPresentation(presentation, seenAt);
                } catch (RuntimeException e) {
                    log.warn("Could not record a question presentation for quiz {} round {}",
                            presentation.sessionId(), presentation.round(), e);
                }
            });
        } catch (RejectedExecutionException e) {
            log.warn("Could not queue a question presentation for quiz {} round {}",
                    presentation.sessionId(), presentation.round());
        }
    }

    public void stop() {
        writer.shutdown();
    }
}
