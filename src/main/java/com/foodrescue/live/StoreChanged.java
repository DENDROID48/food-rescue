package com.foodrescue.live;

/**
 * Something changed at a store that its open dashboards should show at once. Published inside the
 * transaction; {@link StoreSocketHandler} sends it only after the transaction committed.
 *
 * @param reason RESERVED, CANCELLED, NOT_COLLECTED or PICKED_UP
 */
public record StoreChanged(Long storeId, String reason) {

    public static final String RESERVED = "RESERVED";
    public static final String CANCELLED = "CANCELLED";
    public static final String NOT_COLLECTED = "NOT_COLLECTED";
    public static final String PICKED_UP = "PICKED_UP";
}
