package bybjerrum.dao;

import bybjerrum.entity.Category;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import lombok.RequiredArgsConstructor;
import java.util.List;

@RequiredArgsConstructor
public class CategoryDAO {

    private final EntityManagerFactory emf;

    public Category create(Category category) {
        try (EntityManager em = emf.createEntityManager()) {
            em.getTransaction().begin();
            em.persist(category);
            em.getTransaction().commit();
            return category;
        }
    }

    public Category getByID(Long id) {
        try (EntityManager em = emf.createEntityManager()) {
            return em.find(Category.class, id);
        }
    }

    public List<Category> getByIds(List<Long> ids) {
        try (EntityManager em = emf.createEntityManager()) {
            return em.createQuery("SELECT c FROM Category c WHERE c.active AND c.id IN :ids", Category.class)
                    .setParameter("ids", ids)
                    .getResultList();
        }
    }

    public Category getByName(String name) {
        try (EntityManager em = emf.createEntityManager()) {
            return em.createQuery(
                            "SELECT c FROM Category c WHERE c.name = :name",
                            Category.class
                    )
                    .setParameter("name", name)
                    .getResultStream()
                    .findFirst()
                    .orElse(null);
        }
    }

    public List<Category> getAll() {
        try (EntityManager em = emf.createEntityManager()) {
            return em.createQuery(
                    "SELECT c FROM Category c ORDER BY c.name",
                    Category.class
            ).getResultList();
        }
    }

    public List<Category> getAllActive() {
        try (EntityManager em = emf.createEntityManager()) {
            return em.createQuery("SELECT c FROM Category c WHERE c.active ORDER BY c.name", Category.class)
                    .getResultList();
        }
    }

}
