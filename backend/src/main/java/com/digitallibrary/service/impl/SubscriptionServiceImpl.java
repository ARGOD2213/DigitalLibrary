package com.digitallibrary.service.impl;

import com.digitallibrary.notification.EmailRequestedEvent;
import org.springframework.context.ApplicationEventPublisher;
import com.digitallibrary.dto.CreateSubscriptionPlanRequest;
import com.digitallibrary.dto.SubscriptionPlanResponse;
import com.digitallibrary.dto.UserSubscriptionResponse;
import com.digitallibrary.entity.AppUser;
import com.digitallibrary.entity.SubscriptionPlan;
import com.digitallibrary.entity.UserSubscription;
import com.digitallibrary.exception.ResourceNotFoundException;
import com.digitallibrary.repository.AppUserRepository;
import com.digitallibrary.repository.SubscriptionPlanRepository;
import com.digitallibrary.repository.UserSubscriptionRepository;
import com.digitallibrary.service.SubscriptionService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

@Service
public class SubscriptionServiceImpl implements SubscriptionService {

    private final SubscriptionPlanRepository planRepository;
    private final UserSubscriptionRepository userSubscriptionRepository;
    private final AppUserRepository appUserRepository;
    private final ApplicationEventPublisher eventPublisher;

    /** Same switch as the MOCK payment gateway: paid plans can be self-granted only in demo mode. */
    @Value("${app.payment.mock-gateway-enabled:true}")
    private boolean mockGatewayEnabled;

    public SubscriptionServiceImpl(SubscriptionPlanRepository planRepository,
                                   UserSubscriptionRepository userSubscriptionRepository,
                                   AppUserRepository appUserRepository,
                                   ApplicationEventPublisher eventPublisher) {
        this.planRepository = planRepository;
        this.userSubscriptionRepository = userSubscriptionRepository;
        this.appUserRepository = appUserRepository;
        this.eventPublisher = eventPublisher;
    }

    /** Plans change rarely and are read on every pricing page, so they are cached (TTL 10 min). */
    @Override
    @Cacheable(value = "subscriptionPlans")
    public List<SubscriptionPlanResponse> getActivePlans() {
        List<SubscriptionPlanResponse> plans = new ArrayList<>();
        for (SubscriptionPlan plan : planRepository.findByActiveTrue()) {
            plans.add(SubscriptionPlanResponse.fromEntity(plan));
        }
        return plans;
    }

    /** A new plan must show up immediately, so the cached plan list is evicted. */
    @Override
    @Transactional
    @CacheEvict(value = "subscriptionPlans", allEntries = true)
    public SubscriptionPlanResponse createPlan(CreateSubscriptionPlanRequest request) {
        SubscriptionPlan plan = new SubscriptionPlan(
                request.getName(),
                request.getPlanType(),
                request.getPrice(),
                request.getDurationDays(),
                request.getMaxDownloadsPerMonth()
        );
        plan.setFeaturesJson(request.getFeaturesJson());
        SubscriptionPlan savedPlan = planRepository.save(plan);
        return SubscriptionPlanResponse.fromEntity(savedPlan);
    }

    @Override
    @Transactional
    public UserSubscriptionResponse subscribeUser(String userEmail, Long planId) {
        AppUser user = appUserRepository.findByEmail(userEmail)
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));

        SubscriptionPlan plan = planRepository.findById(planId)
                .orElseThrow(() -> new ResourceNotFoundException("Subscription plan not found"));
        // Paid plans are activated without a real payment step (demo flow, like the MOCK
        // gateway); when the mock gateway is switched off they cannot be self-granted.
        if (!mockGatewayEnabled && plan.getPrice() != null && plan.getPrice().signum() > 0) {
            throw new IllegalArgumentException("Paid subscriptions require a configured payment gateway");
        }

        // At most one ACTIVE subscription per user: the old one is cancelled in the same
        // transaction that creates the new one, so both changes commit or neither does.
        Optional<UserSubscription> existingActive =
                userSubscriptionRepository.findByUserIdAndStatus(user.getId(), "ACTIVE");
        if (existingActive.isPresent()) {
            UserSubscription oldSubscription = existingActive.get();
            oldSubscription.setStatus("CANCELLED");
            oldSubscription.setEndDate(LocalDateTime.now());
            // saveAndFlush, not save: the UPDATE must reach the database before the INSERT
            // below, otherwise the unique index uk_one_active_subscription_per_user would
            // still see the old row as ACTIVE and reject the new one.
            userSubscriptionRepository.saveAndFlush(oldSubscription);
        }

        LocalDateTime startDate = LocalDateTime.now();
        LocalDateTime endDate = startDate.plusDays(plan.getDurationDays());

        UserSubscription subscription = new UserSubscription(user, plan, startDate, endDate);
        // No payment step for subscriptions yet (demo flow): the subscription is active at once.
        subscription.setStatus("ACTIVE");

        UserSubscription savedSubscription = userSubscriptionRepository.save(subscription);

        // Send Notification
        String subject = "Subscription Confirmed - Digital Library";
        String body = "You have successfully subscribed to the '" + plan.getName() + "' plan. It is valid until " + endDate.toString() + ".";
        eventPublisher.publishEvent(new EmailRequestedEvent(user.getEmail(), subject, body));

        return UserSubscriptionResponse.fromEntity(savedSubscription);
    }

    @Override
    public UserSubscriptionResponse getCurrentSubscription(String userEmail) {
        AppUser user = appUserRepository.findByEmail(userEmail)
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));

        // Prefer the ACTIVE subscription; otherwise show the most recent one (expired/cancelled).
        Optional<UserSubscription> activeSubscription =
                userSubscriptionRepository.findByUserIdAndStatus(user.getId(), "ACTIVE");
        if (activeSubscription.isPresent()) {
            return UserSubscriptionResponse.fromEntity(activeSubscription.get());
        }

        List<UserSubscription> allSubscriptions =
                userSubscriptionRepository.findByUserIdOrderByCreatedAtDesc(user.getId());
        if (!allSubscriptions.isEmpty()) {
            return UserSubscriptionResponse.fromEntity(allSubscriptions.get(0));
        }
        return null;
    }

    /** Called nightly by SubscriptionExpiryScheduler: ACTIVE rows past their end date become EXPIRED. */
    @Override
    @Transactional
    public void processExpiredSubscriptions() {
        LocalDateTime now = LocalDateTime.now();
        List<UserSubscription> expiredSubs = userSubscriptionRepository.findExpiredSubscriptions(now);

        for (UserSubscription subscription : expiredSubs) {
            subscription.setStatus("EXPIRED");
            userSubscriptionRepository.save(subscription);

            String subject = "Subscription Expired - Digital Library";
            String body = "Your '" + subscription.getPlan().getName() + "' subscription has expired on "
                    + subscription.getEndDate() + ". Please renew to continue enjoying premium features.";
            eventPublisher.publishEvent(new EmailRequestedEvent(subscription.getUser().getEmail(), subject, body));
        }
    }
}
