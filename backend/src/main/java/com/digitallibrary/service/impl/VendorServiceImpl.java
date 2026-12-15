package com.digitallibrary.service.impl;

import com.digitallibrary.notification.EmailRequestedEvent;
import org.springframework.context.ApplicationEventPublisher;
import com.digitallibrary.dto.BookResponse;
import com.digitallibrary.dto.CommissionResponse;
import com.digitallibrary.dto.PageResponse;
import com.digitallibrary.dto.VendorApplicationRequest;
import com.digitallibrary.dto.VendorResponse;
import com.digitallibrary.entity.AppUser;
import com.digitallibrary.entity.Book;
import com.digitallibrary.entity.Commission;
import com.digitallibrary.entity.VendorProfile;
import com.digitallibrary.enums.UserRole;
import com.digitallibrary.exception.DuplicateResourceException;
import com.digitallibrary.exception.ResourceNotFoundException;
import com.digitallibrary.repository.AppUserRepository;
import com.digitallibrary.repository.BookRepository;
import com.digitallibrary.repository.CommissionRepository;
import com.digitallibrary.repository.VendorProfileRepository;
import com.digitallibrary.service.VendorService;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;

@Service
public class VendorServiceImpl implements VendorService {

    private final VendorProfileRepository vendorProfileRepository;
    private final AppUserRepository appUserRepository;
    private final ApplicationEventPublisher eventPublisher;
    private final BookRepository bookRepository;
    private final CommissionRepository commissionRepository;

    public VendorServiceImpl(VendorProfileRepository vendorProfileRepository,
                             AppUserRepository appUserRepository,
                             ApplicationEventPublisher eventPublisher,
                             BookRepository bookRepository,
                             CommissionRepository commissionRepository) {
        this.vendorProfileRepository = vendorProfileRepository;
        this.appUserRepository = appUserRepository;
        this.eventPublisher = eventPublisher;
        this.bookRepository = bookRepository;
        this.commissionRepository = commissionRepository;
    }

    @Override
    @Transactional
    public VendorResponse applyForVendor(String userEmail, VendorApplicationRequest request) {
        AppUser user = appUserRepository.findByEmail(userEmail)
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));

        // Friendly check first; vendor_profiles.user_id is also UNIQUE in the database,
        // so a double-submitted application can never create two profiles.
        if (vendorProfileRepository.existsByUserId(user.getId())) {
            throw new DuplicateResourceException("You have already submitted a vendor application");
        }

        VendorProfile profile = new VendorProfile(user, request.getStoreName(), request.getBio());
        VendorProfile savedProfile = vendorProfileRepository.save(profile);
        return VendorResponse.fromEntity(savedProfile);
    }

    @Override
    @Transactional(readOnly = true)
    public VendorResponse getVendorProfile(String userEmail) {
        VendorProfile profile = vendorProfileRepository.findByUserEmail(userEmail)
                .orElseThrow(() -> new ResourceNotFoundException("Vendor profile not found for this user"));
        return VendorResponse.fromEntity(profile);
    }

    @Override
    @Transactional(readOnly = true)
    public PageResponse<VendorResponse> getPendingApplications(int page, int size) {
        Pageable oldestFirst = PageRequest.of(page, size, Sort.by(Sort.Direction.ASC, "createdAt"));
        Page<VendorProfile> profiles = vendorProfileRepository.findByStatus("PENDING", oldestFirst);
        return PageResponse.fromPage(profiles.map(VendorResponse::fromEntity));
    }

    @Override
    @Transactional
    public VendorResponse approveVendor(Long vendorId, BigDecimal commissionRate) {
        VendorProfile profile = vendorProfileRepository.findById(vendorId)
                .orElseThrow(() -> new ResourceNotFoundException("Vendor application not found"));

        if (commissionRate != null
                && (commissionRate.signum() < 0 || commissionRate.compareTo(new BigDecimal("100")) > 0)) {
            throw new IllegalArgumentException("Commission rate must be between 0 and 100 percent");
        }

        profile.setStatus("APPROVED");
        profile.setApprovedAt(LocalDateTime.now());
        if (commissionRate != null) {
            profile.setCommissionRate(commissionRate);
        }

        // Approval upgrades the account role. JwtAuthenticationFilter reloads the role from
        // the database on every request, so the user is a VENDOR from their next call on.
        AppUser user = profile.getUser();
        if (user.getRole() != UserRole.ROLE_VENDOR) {
            user.setRole(UserRole.ROLE_VENDOR);
            appUserRepository.save(user);
        }

        VendorProfile savedProfile = vendorProfileRepository.save(profile);

        // Send Notification
        String subject = "Vendor Application Approved - Digital Library";
        String body = "Congratulations! Your vendor application for '" + profile.getStoreName() + "' has been approved.";
        eventPublisher.publishEvent(new EmailRequestedEvent(user.getEmail(), subject, body));

        return VendorResponse.fromEntity(savedProfile);
    }

    @Override
    @Transactional
    public VendorResponse rejectVendor(Long vendorId, String reason) {
        VendorProfile profile = vendorProfileRepository.findById(vendorId)
                .orElseThrow(() -> new ResourceNotFoundException("Vendor application not found"));

        profile.setStatus("REJECTED");
        // The reason is not stored (no column for it); it is only sent in the email below.
        VendorProfile savedProfile = vendorProfileRepository.save(profile);

        AppUser user = profile.getUser();
        
        // Send Notification
        String subject = "Vendor Application Update - Digital Library";
        String reasonText = "Not specified";
        if (reason != null) {
            reasonText = reason;
        }
        String body = "We regret to inform you that your vendor application for '" + profile.getStoreName()
                + "' has been rejected. Reason: " + reasonText;
        eventPublisher.publishEvent(new EmailRequestedEvent(user.getEmail(), subject, body));

        return VendorResponse.fromEntity(savedProfile);
    }

    @Override
    @Transactional(readOnly = true)
    public PageResponse<BookResponse> getVendorBooks(String userEmail, int page, int size) {
        Pageable pageable = PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "createdAt"));
        Page<Book> books = bookRepository.findByVendorProfileUserEmailAndDeletedAtIsNull(userEmail, pageable);
        return PageResponse.fromPage(books.map(BookResponse::fromEntity));
    }

    @Override
    @Transactional(readOnly = true)
    public PageResponse<CommissionResponse> getVendorCommissions(String userEmail, int page, int size) {
        Pageable pageable = PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "createdAt"));
        Page<Commission> commissions = commissionRepository.findByVendorProfileUserEmail(userEmail, pageable);
        return PageResponse.fromPage(commissions.map(CommissionResponse::fromEntity));
    }
}
