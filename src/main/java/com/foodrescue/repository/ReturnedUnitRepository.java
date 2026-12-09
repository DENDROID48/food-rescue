package com.foodrescue.repository;

import com.foodrescue.domain.ReturnedUnit;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.List;

public interface ReturnedUnitRepository extends JpaRepository<ReturnedUnit, Long> {

    @EntityGraph(attributePaths = "foodItem")
    List<ReturnedUnit> findByStoreIdAndCreatedAtAfterOrderByCreatedAtDesc(Long storeId, Instant since);
}
