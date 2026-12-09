package com.foodrescue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.foodrescue.domain.Order;
import com.foodrescue.repository.FoodItemRepository;
import com.foodrescue.repository.OrderRepository;
import com.foodrescue.service.GeocodingService;
import com.foodrescue.service.ReservationExpiryJob;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Food from cancelled or uncollected reservations: the shop is told and chooses; late cancels count. */
@SpringBootTest(properties = "foodrescue.geocoding.enabled=false")
@AutoConfigureMockMvc
class ReturnedUnitsIntegrationTest {

    private static final AtomicInteger SPOT = new AtomicInteger();

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired OrderRepository orderRepository;
    @Autowired FoodItemRepository foodItemRepository;
    @Autowired ReservationExpiryJob expiryJob;
    @MockitoBean GeocodingService geocodingService;

    private ResultActions call(MockHttpServletRequestBuilder request, String token, Object body) throws Exception {
        if (token != null) request.header("Authorization", "Bearer " + token);
        if (body != null) request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
        return mvc.perform(request);
    }

    private JsonNode read(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString());
    }

    private String register(String role) throws Exception {
        return read(call(post("/api/v1/users"), null, Map.of("fullName", "Test " + role, "email",
                role.toLowerCase() + "-" + UUID.randomUUID() + "@test.ro", "password", "demo1234", "role", role, "acceptTerms", true))
                .andExpect(status().isCreated())).get("token").asText();
    }

    /** A store far from every other test's, with one offer of 10 units: {storeId, itemId}. */
    private long[] store(String owner) throws Exception {
        double lat = 44.0 + SPOT.incrementAndGet() * 0.05;
        long storeId = read(call(post("/api/v1/stores"), owner, Map.of("name", "Return Shop", "address", "Strada Test, Craiova",
                "latitude", lat, "longitude", 23.8)).andExpect(status().isCreated())).get("id").asLong();
        long itemId = read(call(post("/api/v1/stores/" + storeId + "/food-items"), owner, Map.of("name", "Soup",
                "originalPrice", 20, "discountedPrice", 8, "quantityAvailable", 10, "payItForwardQuantity", 0,
                "expiresAt", Instant.now().plus(Duration.ofHours(5)).toString())).andExpect(status().isCreated())).get("id").asLong();
        return new long[]{storeId, itemId};
    }

    private long reserve(String customer, long itemId, int quantity) throws Exception {
        return read(call(post("/api/v1/food-items/" + itemId + "/reservations"), customer, Map.of("quantity", quantity))
                .andExpect(status().isCreated())).get("orderId").asLong();
    }

    private int available(long itemId) {
        return foodItemRepository.findById(itemId).orElseThrow().getQuantityAvailable();
    }

    @Test
    void byDefaultCancelledFoodStaysInTheAppAndTheShopCanTakeItOff() throws Exception {
        String owner = register("STORE_OWNER");
        long[] s = store(owner);
        String customer = register("CONSUMER");
        long order = reserve(customer, s[1], 2);
        assertThat(available(s[1])).isEqualTo(8);
        call(post("/api/v1/orders/" + order + "/cancel"), customer, null).andExpect(status().isOk());
        assertThat(available(s[1])).isEqualTo(10);

        JsonNode back = read(call(get("/api/v1/stores/" + s[0] + "/returns"), owner, null).andExpect(status().isOk()));
        assertThat(back).hasSize(1);
        assertThat(back.get(0).get("reason").asText()).isEqualTo("CANCELLED");
        assertThat(back.get(0).get("quantity").asInt()).isEqualTo(2);
        assertThat(back.get(0).get("decidable").asBoolean()).isTrue();

        long id = back.get(0).get("id").asLong();
        call(post("/api/v1/stores/" + s[0] + "/returns/" + id + "/decision"), owner, Map.of("decision", "SHOP"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.removed").value(2)).andExpect(jsonPath("$.decidable").value(false));
        assertThat(available(s[1])).isEqualTo(8);
        call(post("/api/v1/stores/" + s[0] + "/returns/" + id + "/decision"), owner, Map.of("decision", "APP"))
                .andExpect(status().isConflict());
        // Other owners neither see nor decide.
        call(get("/api/v1/stores/" + s[0] + "/returns"), register("STORE_OWNER"), null).andExpect(status().isForbidden());
    }

    @Test
    void takingFoodOffTheAppNeverGoesBelowWhatIsLeft() throws Exception {
        String owner = register("STORE_OWNER");
        long[] s = store(owner);
        String customer = register("CONSUMER");
        call(post("/api/v1/orders/" + reserve(customer, s[1], 3) + "/cancel"), customer, null).andExpect(status().isOk());
        reserve(register("CONSUMER"), s[1], 5);
        reserve(register("CONSUMER"), s[1], 4); // only 1 left in the app now
        long id = read(call(get("/api/v1/stores/" + s[0] + "/returns"), owner, null)).get(0).get("id").asLong();
        call(post("/api/v1/stores/" + s[0] + "/returns/" + id + "/decision"), owner, Map.of("decision", "SHOP"))
                .andExpect(jsonPath("$.removed").value(1));
        assertThat(available(s[1])).isZero();
    }

    @Test
    void aShopThatAlwaysWantsItBackOnTheShelfGetsIt() throws Exception {
        String owner = register("STORE_OWNER");
        long[] s = store(owner);
        call(put("/api/v1/stores/" + s[0]), owner, Map.of("name", "Return Shop", "address", "Strada Test, Craiova",
                "returnedUnits", "SHOP")).andExpect(status().isOk()).andExpect(jsonPath("$.returnedUnits").value("SHOP"));
        String customer = register("CONSUMER");
        call(post("/api/v1/orders/" + reserve(customer, s[1], 2) + "/cancel"), customer, null).andExpect(status().isOk());
        assertThat(available(s[1])).isEqualTo(8);
        JsonNode back = read(call(get("/api/v1/stores/" + s[0] + "/returns"), owner, null)).get(0);
        assertThat(back.get("decision").asText()).isEqualTo("SHOP");
        assertThat(back.get("removed").asInt()).isEqualTo(2);
    }

    @Test
    void foodBackInTheAppIsAnnouncedToFollowersButNotToWhoCancelled() throws Exception {
        String owner = register("STORE_OWNER");
        long[] s = store(owner);
        String fan = register("CONSUMER");
        call(put("/api/v1/me/favourites/stores/" + s[0]), fan, null).andExpect(status().is2xxSuccessful());
        call(put("/api/v1/me/radar-profile"), fan, Map.of("personalised", true, "notifyFavourites", true, "timeZone", "Europe/Bucharest"))
                .andExpect(status().isOk());
        String customer = register("CONSUMER");
        call(put("/api/v1/me/favourites/stores/" + s[0]), customer, null).andExpect(status().is2xxSuccessful());
        call(put("/api/v1/me/radar-profile"), customer, Map.of("personalised", true, "notifyFavourites", true, "timeZone", "Europe/Bucharest"))
                .andExpect(status().isOk());
        call(post("/api/v1/orders/" + reserve(customer, s[1], 1) + "/cancel"), customer, null).andExpect(status().isOk());

        JsonNode inbox = read(call(get("/api/v1/me/notifications"), fan, null)).get("items");
        assertThat(inbox).hasSize(1);
        assertThat(inbox.get(0).get("title").asText()).isEqualTo("Back in stock at Return Shop");
        assertThat(inbox.get(0).get("body").asText()).startsWith("Soup is available again for 8.00 lei · until ");
        assertThat(read(call(get("/api/v1/me/notifications"), customer, null)).get("items")).isEmpty();
    }

    @Test
    void cancellingJustBeforePickupEndsCountsAsAMissedPickup() throws Exception {
        long[] s = store(register("STORE_OWNER"));
        String customer = register("CONSUMER");
        long early = reserve(customer, s[1], 1);
        call(post("/api/v1/orders/" + early + "/cancel"), customer, null).andExpect(status().isOk());
        assertThat(read(call(get("/api/v1/orders/standing"), customer, null)).get("noShows").asInt()).isZero();

        long late = reserve(customer, s[1], 1);
        Order o = orderRepository.findById(late).orElseThrow();
        o.setPickupDeadline(Instant.now().plus(Duration.ofMinutes(10)));
        orderRepository.save(o);
        call(post("/api/v1/orders/" + late + "/cancel"), customer, null).andExpect(status().isOk());
        assertThat(read(call(get("/api/v1/orders/standing"), customer, null)).get("noShows").asInt()).isEqualTo(1);
        mvc.perform(get("/api/v1/settings")).andExpect(jsonPath("$.lateCancelMinutes").value(30));
    }

    @Test
    void uncollectedFoodComesBackToo() throws Exception {
        String owner = register("STORE_OWNER");
        long[] s = store(owner);
        String customer = register("CONSUMER");
        long order = reserve(customer, s[1], 2);
        Order o = orderRepository.findById(order).orElseThrow();
        o.setPickupDeadline(Instant.now().minus(Duration.ofMinutes(1)));
        orderRepository.save(o);
        expiryJob.releaseExpiredReservations();
        JsonNode back = read(call(get("/api/v1/stores/" + s[0] + "/returns"), owner, null));
        assertThat(back).hasSize(1);
        assertThat(back.get(0).get("reason").asText()).isEqualTo("NOT_COLLECTED");
        assertThat(available(s[1])).isEqualTo(10);
    }
}
