package com.foodrescue.domain;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/** Units that came back from one cancelled or uncollected reservation, and what the shop did with them. */
@Entity
@Table(name = "returned_unit")
@Getter
@Setter
@NoArgsConstructor
public class ReturnedUnit {

    public enum Reason { CANCELLED, NOT_COLLECTED }

    public enum Decision { APP, SHOP }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private Long storeId;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "food_item_id")
    private FoodItem foodItem;

    @Column(nullable = false)
    private Long orderId;

    @Column(nullable = false)
    private int quantity;

    /** Pay-It-Forward units rather than units for sale. */
    @Column(nullable = false)
    private boolean free;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private Reason reason;

    @Column(nullable = false)
    private Instant createdAt;

    @Enumerated(EnumType.STRING)
    @Column(length = 10)
    private Decision decision;

    private Instant decidedAt;

    @Column(nullable = false)
    private int removed;
}
