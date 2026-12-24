package bybjerrum.service;

import jakarta.persistence.EntityManager;
import org.hibernate.SessionFactory;

import java.util.function.Function;

final class CatalogueWrite {
    private static final long QUESTION_BANK_WRITE_LOCK = 101_041_020L;

    private CatalogueWrite() {}

    static <T> T execute(SessionFactory database, Function<EntityManager, T> operation) {
        return database.fromTransaction(em -> {
            // Serialize catalogue writes, including duplicate checks, across requests and JVMs.
            em.createNativeQuery("SELECT 1 FROM pg_advisory_xact_lock(:key)", Integer.class)
                    .setParameter("key", QUESTION_BANK_WRITE_LOCK).getSingleResult();
            return operation.apply(em);
        });
    }
}
