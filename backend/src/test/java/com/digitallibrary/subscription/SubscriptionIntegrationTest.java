package com.digitallibrary.subscription;

import com.digitallibrary.BaseIntegrationTest;
import com.digitallibrary.entity.AppUser;
import com.digitallibrary.entity.Book;
import com.digitallibrary.entity.SubscriptionPlan;
import com.digitallibrary.entity.UserSubscription;
import com.digitallibrary.repository.SubscriptionPlanRepository;
import com.digitallibrary.repository.UserSubscriptionRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class SubscriptionIntegrationTest extends BaseIntegrationTest {

    @Autowired private SubscriptionPlanRepository planRepository;
    @Autowired private UserSubscriptionRepository userSubscriptionRepository;

    @Test
    void plans_areCachedInRedis_andEvictedWhenAdminAddsAPlan() throws Exception {
        planRepository.save(new SubscriptionPlan("Monthly", "MONTHLY", new BigDecimal("199"), 30, 10));
        String reader = "Bearer " + tokenFor(createUser("plans-reader@example.com", "ROLE_USER"));

        mockMvc.perform(get("/api/subscriptions/plans").header("Authorization", reader))
                .andExpect(jsonPath("$.data.length()").value(1));
        assertThat(redisTemplate.keys("subscriptionPlans::*")).isNotEmpty();

        // A plan inserted behind the service is not visible yet (served from cache)...
        planRepository.save(new SubscriptionPlan("Hidden", "MONTHLY", new BigDecimal("99"), 30, 5));
        mockMvc.perform(get("/api/subscriptions/plans").header("Authorization", reader))
                .andExpect(jsonPath("$.data.length()").value(1));

        // ...until an admin write through the service evicts the cache.
        AppUser admin = createUser("plans-admin@example.com", "ROLE_ADMIN");
        mockMvc.perform(post("/api/subscriptions/plans")
                        .header("Authorization", "Bearer " + tokenFor(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Yearly\",\"planType\":\"YEARLY\",\"price\":1999,\"durationDays\":365,\"maxDownloadsPerMonth\":50}"))
                .andExpect(status().is2xxSuccessful());

        mockMvc.perform(get("/api/subscriptions/plans").header("Authorization", reader))
                .andExpect(jsonPath("$.data.length()").value(3));
    }

    @Test
    void activeSubscriber_canReadPaidBook_butLapsedOneCannot() throws Exception {
        AppUser vendor = createUser("pub@example.com", "ROLE_VENDOR");
        Book book = createOwnedBook("Subscriber Book", vendor, new BigDecimal("500"));
        book.setFileName("sub.pdf");
        bookRepository.save(book);
        SubscriptionPlan plan = planRepository.save(new SubscriptionPlan("Monthly", "MONTHLY", new BigDecimal("199"), 30, 10));

        AppUser active = createUser("active@example.com", "ROLE_USER");
        userSubscriptionRepository.save(new UserSubscription(active, plan, LocalDateTime.now().minusDays(1), LocalDateTime.now().plusDays(29)));

        // Still marked ACTIVE (the nightly expiry job has not run yet) but past its end date.
        AppUser lapsed = createUser("lapsed@example.com", "ROLE_USER");
        userSubscriptionRepository.save(new UserSubscription(lapsed, plan, LocalDateTime.now().minusDays(31), LocalDateTime.now().minusHours(1)));

        mockMvc.perform(get("/api/books/" + book.getId() + "/access-url").header("Authorization", "Bearer " + tokenFor(active)))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/books/" + book.getId() + "/access-url").header("Authorization", "Bearer " + tokenFor(lapsed)))
                .andExpect(status().isForbidden());
    }
}
