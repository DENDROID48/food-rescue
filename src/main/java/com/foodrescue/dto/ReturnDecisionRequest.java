package com.foodrescue.dto;

import com.foodrescue.domain.ReturnedUnit;
import jakarta.validation.constraints.NotNull;

/** {"decision": "SHOP"} takes the units off the app; "APP" keeps them reservable. */
public record ReturnDecisionRequest(@NotNull ReturnedUnit.Decision decision) {
}
