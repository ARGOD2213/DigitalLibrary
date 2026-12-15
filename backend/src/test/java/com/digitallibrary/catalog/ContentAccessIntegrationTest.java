package com.digitallibrary.catalog;

import com.digitallibrary.BaseIntegrationTest;
import com.digitallibrary.entity.AppUser;
import com.digitallibrary.entity.Book;
import com.digitallibrary.entity.Order;
import com.digitallibrary.entity.OrderItem;
import com.digitallibrary.repository.OrderRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Pre-signed content URLs are only issued to entitled readers. */
class ContentAccessIntegrationTest extends BaseIntegrationTest {

    @Autowired private OrderRepository orderRepository;

    private AppUser vendor;
    private Book paidBook;

    @BeforeEach
    void setUp() {
        vendor = createUser("author@example.com", "ROLE_VENDOR");
        paidBook = createOwnedBook("Premium Book", vendor, new BigDecimal("300.00"));
        paidBook.setFileName("premium.pdf");
        bookRepository.save(paidBook);
    }

    private void paidOrder(AppUser buyer, String status) {
        Order order = new Order("ORD-" + System.nanoTime(), buyer, paidBook.getPrice());
        order.setStatus(status);
        order.getItems().add(new OrderItem(order, paidBook, null, paidBook.getPrice(), BigDecimal.ZERO, BigDecimal.ZERO));
        orderRepository.save(order);
    }

    private String url() {
        return "/api/books/" + paidBook.getId() + "/access-url";
    }

    @Test
    void readerWithoutPurchase_is403() throws Exception {
        AppUser reader = createUser("freeloader@example.com", "ROLE_USER");
        mockMvc.perform(get(url()).header("Authorization", "Bearer " + tokenFor(reader)))
                .andExpect(status().isForbidden());
    }

    @Test
    void pendingOrder_isNotEnough() throws Exception {
        AppUser reader = createUser("pending@example.com", "ROLE_USER");
        paidOrder(reader, "PENDING");
        mockMvc.perform(get(url()).header("Authorization", "Bearer " + tokenFor(reader)))
                .andExpect(status().isForbidden());
    }

    @Test
    void buyer_owner_andAdmin_getAUrl() throws Exception {
        AppUser buyer = createUser("buyer@example.com", "ROLE_USER");
        paidOrder(buyer, "PAID");
        AppUser admin = createUser("root@example.com", "ROLE_ADMIN");

        for (AppUser who : new AppUser[]{buyer, vendor, admin}) {
            mockMvc.perform(get(url()).header("Authorization", "Bearer " + tokenFor(who)))
                    .andExpect(status().isOk());
        }
    }

    @Test
    void anonymous_is401() throws Exception {
        mockMvc.perform(get(url())).andExpect(status().isUnauthorized());
    }

    @Test
    void freeBook_isOpenToAnySignedInReader() throws Exception {
        Book free = createBook("Free Book", "Technology", true);
        free.setFileName("free.pdf");
        bookRepository.save(free);
        AppUser reader = createUser("reader@example.com", "ROLE_USER");
        mockMvc.perform(get("/api/books/" + free.getId() + "/access-url").header("Authorization", "Bearer " + tokenFor(reader)))
                .andExpect(status().isOk());
    }

    @Test
    void fileEndpoint_doesNotServeOutsideStorageFolder() throws Exception {
        mockMvc.perform(get("/api/files/..")).andExpect(status().is4xxClientError());
    }
}
