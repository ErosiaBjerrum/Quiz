package bybjerrum.service;

import bybjerrum.dao.QuestionHistoryDAO;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class QuestionPresentationServiceTest {
    @Test
    void shutdownDrainsPresentationsAlreadyQueued() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var saved = new ArrayList<Integer>();
        var service = new QuestionPresentationService(new QuestionHistoryDAO(null) {
            @Override
            public void recordPresentation(Presentation presentation, Instant seenAt) {
                started.countDown();
                try {
                    if (release.await(5, TimeUnit.SECONDS)) saved.add(presentation.round());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }, Clock.systemUTC());

        service.enqueue(new QuestionHistoryDAO.Presentation(1, 1, 1, 1));
        try {
            assertTrue(started.await(2, TimeUnit.SECONDS));
            service.enqueue(new QuestionHistoryDAO.Presentation(1, 1, 2, 2));
            release.countDown();
            service.stop();
            assertEquals(List.of(1, 2), saved);
        } finally {
            release.countDown();
            service.stop();
        }
    }

    @Test
    void shutdownInterruptsAWriterAfterTheBoundedWait() throws Exception {
        var started = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var service = new QuestionPresentationService(new QuestionHistoryDAO(null) {
            @Override
            public void recordPresentation(Presentation presentation, Instant seenAt) {
                started.countDown();
                try {
                    new CountDownLatch(1).await();
                } catch (InterruptedException e) {
                    interrupted.countDown();
                    Thread.currentThread().interrupt();
                }
            }
        }, Clock.systemUTC());

        service.enqueue(new QuestionHistoryDAO.Presentation(1, 1, 1, 1));
        assertTrue(started.await(2, TimeUnit.SECONDS));
        service.stop();
        assertTrue(interrupted.await(2, TimeUnit.SECONDS));
    }
}
