package bybjerrum.service;

import bybjerrum.entity.Category;
import bybjerrum.entity.CategoryIcon;
import com.fasterxml.jackson.databind.JsonNode;
import io.javalin.http.ConflictResponse;
import io.javalin.http.NotFoundResponse;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.LockModeType;
import org.hibernate.SessionFactory;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public class CategoryAdminService {
    public static final int MAX_ICON_BYTES = 2 * 1024 * 1024;
    private final SessionFactory database;

    public CategoryAdminService(EntityManagerFactory database) {
        this.database = database.unwrap(SessionFactory.class);
    }

    public record CategoryRow(Long id, String name, boolean active, String iconKey, long questionCount, boolean canDelete) {}
    public record IconEntry(UUID iconKey, String name) {}
    private record CategoryCount(Long id, String name, Boolean active, String iconKey, Long questionCount, Long references) {}

    public List<CategoryRow> overview() {
        return database.fromSession(em -> {
            var counts = em.createQuery("""
                    SELECT c.id, c.name, c.active, c.iconKey,
                        count(case when q.replaced = false then q.id else null end), count(q.id)
                    FROM Category c LEFT JOIN Question q ON q.category = c
                    GROUP BY c.id, c.name, c.active, c.iconKey ORDER BY lower(c.name), c.id
                    """, CategoryCount.class).getResultList();
            var usedByQuizzes = new HashSet<>(em.createQuery("""
                    SELECT DISTINCT s.category.id FROM QuizSession s WHERE s.category IS NOT NULL
                    """, Long.class).getResultList());
            usedByQuizzes.addAll(em.createQuery("""
                    SELECT DISTINCT c.id FROM QuizSession s JOIN s.categoryFilters c
                    """, Long.class).getResultList());
            return counts.stream().map(count -> new CategoryRow(count.id(), count.name(), count.active(),
                    count.iconKey(), count.questionCount(), count.references() == 0 && !usedByQuizzes.contains(count.id()))).toList();
        });
    }

    public Category save(Long id, JsonNode body) {
        if (!body.isObject()) throw new IllegalArgumentException("Angiv en kategori.");
        String name = QuestionAdminService.requiredText(body.path("name"), "Kategorinavn", 100);
        return CatalogueWrite.execute(database, em -> {
            var category = id == null ? new Category(name) : find(em, id);
            boolean duplicate = em.createQuery("SELECT c FROM Category c", Category.class).getResultList().stream()
                    .anyMatch(existing -> !existing.getId().equals(id)
                            && QuestionAdminService.key(existing.getName()).equals(QuestionAdminService.key(name)));
            if (duplicate) {
                throw new ConflictResponse("Kategorien »" + name + "« findes allerede.", Map.of("code", "DUPLICATE_CATEGORY"));
            }
            category.setName(name);
            if (body.has("active") || id != null) {
                if (!body.path("active").isBoolean()) throw new IllegalArgumentException("Vælg aktiv eller inaktiv.");
                category.setActive(body.path("active").booleanValue());
            }
            if (body.has("iconKey") || id != null) {
                String key = body.path("iconKey").asText("");
                if (!availableIcon(em, key)) throw new IllegalArgumentException("Vælg et tilgængeligt kategoriikon.");
                category.setIconKey(key);
            }
            if (id == null) em.persist(category);
            return category;
        });
    }

    public void delete(long id) {
        CatalogueWrite.execute(database, em -> {
            var category = em.find(Category.class, id, LockModeType.PESSIMISTIC_WRITE);
            if (category == null) throw new NotFoundResponse("Kategorien findes ikke.");
            if (hasReference(em, "SELECT count(q) FROM Question q WHERE q.category.id = :id", id)
                    || hasReference(em, "SELECT count(s) FROM QuizSession s WHERE s.category.id = :id", id)
                    || hasReference(em, "SELECT count(s) FROM QuizSession s JOIN s.categoryFilters c WHERE c.id = :id", id)) {
                throw new ConflictResponse("Kategorien kan ikke slettes, fordi den er knyttet til spørgsmål eller tidligere quizzer.");
            }
            em.remove(category);
            return null;
        });
    }

    public List<IconEntry> icons() {
        return database.fromSession(em -> em.createQuery("""
                SELECT i.id, i.name FROM CategoryIcon i ORDER BY lower(i.name), i.id
                """, IconEntry.class).getResultList());
    }

    public IconEntry uploadIcon(String name, byte[] bytes, String mediaType) {
        if (mediaType == null || !"image/png".equalsIgnoreCase(mediaType.split(";", 2)[0].trim()) || bytes.length == 0) {
            throw new IllegalArgumentException("Vælg et gyldigt PNG-ikon.");
        }
        if (bytes.length > MAX_ICON_BYTES) throw new IllegalArgumentException("Ikonet må højst fylde 2 MiB.");
        if (name == null || name.isBlank() || name.length() > 255 || name.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Angiv et filnavn på højst 255 tegn.");
        }
        byte[] content;
        try {
            content = QuestionImageUpload.optimizeContent(bytes, "image/png", 512);
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("Ikonet kunne ikke læses som et gyldigt PNG-billede.", error);
        }
        var icon = new CategoryIcon(name.strip(), content);
        database.inTransaction(em -> em.persist(icon));
        return new IconEntry(icon.getId(), icon.getName());
    }

    public CategoryIcon icon(UUID id) {
        return database.fromSession(em -> em.find(CategoryIcon.class, id));
    }

    private static Category find(EntityManager em, long id) {
        var category = em.find(Category.class, id);
        if (category == null) throw new NotFoundResponse("Kategorien findes ikke.");
        return category;
    }

    private static boolean availableIcon(EntityManager em, String key) {
        if (Category.isBuiltinIcon(key)) return true;
        try {
            UUID id = UUID.fromString(key);
            return id.toString().equals(key) && em.find(CategoryIcon.class, id) != null;
        } catch (IllegalArgumentException error) {
            return false;
        }
    }

    private static boolean hasReference(EntityManager em, String query, long id) {
        return em.createQuery(query, Long.class).setParameter("id", id).getSingleResult() > 0;
    }
}
