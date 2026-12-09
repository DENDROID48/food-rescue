package com.foodrescue.dto;

import com.foodrescue.domain.ReturnedUnit;

import java.time.Instant;

/**
 * Food that came back to a store, for the "Came back" list on the Today dashboard.
 *
 * @param decidable true while the shop can still choose (no choice yet and the offer has not ended)
 */
public record ReturnedUnitResponse(Long id, Long foodItemId, String itemName, int quantity, boolean free,
                                   ReturnedUnit.Reason reason, Instant createdAt, ReturnedUnit.Decision decision,
                                   int removed, boolean decidable) {

    public static ReturnedUnitResponse from(ReturnedUnit r, Instant now) {
        return new ReturnedUnitResponse(r.getId(), r.getFoodItem().getId(), r.getFoodItem().getName(), r.getQuantity(),
                r.isFree(), r.getReason(), r.getCreatedAt(), r.getDecision(), r.getRemoved(),
                r.getDecision() == null && r.getFoodItem().isNotExpired(now));
    }
}
