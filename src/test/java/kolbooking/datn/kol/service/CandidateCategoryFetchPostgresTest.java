package kolbooking.datn.kol.service;

import jakarta.persistence.EntityManager;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;
import kolbooking.datn.kol.domain.KolProfile;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = "spring.jpa.properties.hibernate.generate_statistics=true")
@Transactional
@EnabledIfEnvironmentVariable(named = "REVIEW_DISPOSABLE_DB", matches = "true")
class CandidateCategoryFetchPostgresTest {
    @Autowired EntityManager em;

    @Test
    void candidateCategoriesAreLoadedTogetherWithoutChangingMembership() {
        var profiles = em.createQuery("from KolProfile k order by k.id", KolProfile.class).setMaxResults(50).getResultList();
        assertThat(profiles).hasSize(50);
        var stats = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        stats.clear();
        int memberships = profiles.stream().mapToInt(k -> k.getCategories().size()).sum();
        assertThat(stats.getPrepareStatementCount()).isEqualTo(1);
        assertThat(memberships).isEqualTo(((Number) em.createNativeQuery("select count(*) from kol_category " +
                "where kol_profile_id in (select id from kol_profile order by id limit 50)").getSingleResult()).intValue());
    }
}
