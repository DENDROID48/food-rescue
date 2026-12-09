package com.foodrescue.service;

import com.foodrescue.domain.FoodItem;
import com.foodrescue.domain.OfferState;
import com.foodrescue.domain.Order;
import com.foodrescue.domain.OrderType;
import com.foodrescue.domain.ReturnPolicy;
import com.foodrescue.domain.ReturnedUnit;
import com.foodrescue.domain.Store;
import com.foodrescue.dto.ReturnedUnitResponse;
import com.foodrescue.exception.BusinessRuleException;
import com.foodrescue.exception.ResourceNotFoundException;
import com.foodrescue.i18n.Translator;
import com.foodrescue.push.PushMessage;
import com.foodrescue.push.PushRequested;
import com.foodrescue.repository.FoodItemRepository;
import com.foodrescue.repository.ReturnedUnitRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * Food that comes back from a cancelled or uncollected reservation. Staff may have set it aside, so
 * the shop is told at once (the "Came back" list and a push message) and chooses, or has chosen in
 * its store details, whether it stays in the app or goes back on the shelf. Food that stays in the
 * app is announced to customers who favourite it.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ReturnService {

    private final ReturnedUnitRepository repository;
    private final FoodItemRepository foodItemRepository;
    private final StoreService storeService;
    private final AlertService alertService;
    private final Translator translator;
    private final ApplicationEventPublisher events;
    private final Clock clock;

    /**
     * Called right after a reservation's units went back into the offer (the item row is locked).
     * Applies the store's policy and tells the shop.
     */
    @Transactional
    public void cameBack(Order order, FoodItem item, ReturnedUnit.Reason reason) {
        Instant now = clock.instant();
        Store store = item.getStore();
        boolean free = order.getType() == OrderType.PAY_IT_FORWARD;
        ReturnedUnit r = new ReturnedUnit();
        r.setStoreId(store.getId());
        r.setFoodItem(item);
        r.setOrderId(order.getId());
        r.setQuantity(order.getQuantity());
        r.setFree(free);
        r.setReason(reason);
        r.setCreatedAt(now);
        ReturnPolicy policy = store.getReturnedUnits();
        if (policy == ReturnPolicy.SHOP) {
            r.setRemoved(takeOffApp(item, free, order.getQuantity()));
            r.setDecision(ReturnedUnit.Decision.SHOP);
            r.setDecidedAt(now);
        } else if (policy == ReturnPolicy.APP) {
            r.setDecision(ReturnedUnit.Decision.APP);
            r.setDecidedAt(now);
        }
        repository.save(r);

        String what = order.getQuantity() + " × " + item.getName();
        String title = (reason == ReturnedUnit.Reason.CANCELLED ? "Reservation cancelled at " : "Not collected at ") + store.getName();
        String body = switch (policy) {
            case SHOP -> what + ": put it back on the shelf";
            case APP -> what + " is back in the app";
            case ASK -> what + " is back in the app. Keep it there or sell it in the shop?";
        };
        events.publishEvent(new PushRequested(translator.localize(List.of(
                new PushMessage(store.getOwner().getId(), title, body, "/#store", "returns-" + store.getId())))));
        if (policy != ReturnPolicy.SHOP && item.state(now) == OfferState.ACTIVE) {
            alertService.alertBackInStock(item, order.getUser().getId());
        }
        log.info("Store {}: {} unit(s) of item {} came back ({}), policy {}", store.getId(), order.getQuantity(), item.getId(), reason, policy);
    }

    /** Food that came back in the last 24 hours, newest first. */
    @Transactional(readOnly = true)
    public List<ReturnedUnitResponse> recent(Long ownerId, Long storeId) {
        storeService.requireOwnedStore(ownerId, storeId);
        Instant now = clock.instant();
        return repository.findByStoreIdAndCreatedAtAfterOrderByCreatedAtDesc(storeId, now.minus(Duration.ofHours(24))).stream()
                .map(r -> ReturnedUnitResponse.from(r, now)).toList();
    }

    /** The shop's choice for food that came back: keep it in the app, or take it off to sell in the shop. */
    @Transactional
    public ReturnedUnitResponse decide(Long ownerId, Long storeId, Long returnId, ReturnedUnit.Decision decision) {
        storeService.requireOwnedStore(ownerId, storeId);
        ReturnedUnit r = repository.findById(returnId).filter(x -> x.getStoreId().equals(storeId))
                .orElseThrow(() -> new ResourceNotFoundException("Returned food", returnId));
        Instant now = clock.instant();
        if (r.getDecision() != null) {
            throw new BusinessRuleException(HttpStatus.CONFLICT, "This was already decided");
        }
        FoodItem item = foodItemRepository.findByIdForUpdate(r.getFoodItem().getId())
                .orElseThrow(() -> new ResourceNotFoundException("Food item", r.getFoodItem().getId()));
        if (!item.isNotExpired(now)) {
            throw new BusinessRuleException(HttpStatus.CONFLICT, "This offer has already ended");
        }
        if (decision == ReturnedUnit.Decision.SHOP) r.setRemoved(takeOffApp(item, r.isFree(), r.getQuantity()));
        r.setDecision(decision);
        r.setDecidedAt(now);
        log.info("Store {}: returned food {} decided {} ({} taken off the app)", storeId, returnId, decision, r.getRemoved());
        return ReturnedUnitResponse.from(r, now);
    }

    /** Takes up to {@code quantity} units off the app; fewer when someone reserved some again meanwhile. */
    private static int takeOffApp(FoodItem item, boolean free, int quantity) {
        int available = free ? item.getPayItForwardQuantity() : item.getQuantityAvailable();
        int removed = Math.min(quantity, available);
        if (free) item.setPayItForwardQuantity(available - removed);
        else item.setQuantityAvailable(available - removed);
        return removed;
    }
}
