package com.foodrescue.domain;

/** What a store does with food that comes back from a cancelled or uncollected reservation. */
public enum ReturnPolicy {
    /** It stays reservable in the app, and the shop is asked whether to sell it in the shop instead. */
    ASK,
    /** It always stays reservable in the app. */
    APP,
    /** It always comes off the app, so staff put it back on the shelf. */
    SHOP
}
