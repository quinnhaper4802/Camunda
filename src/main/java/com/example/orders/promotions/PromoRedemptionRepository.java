package com.example.orders.promotions;

import jakarta.persistence.LockModeType;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PromoRedemptionRepository extends JpaRepository<PromoRedemptionEntity, String> {

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select r from PromoRedemptionEntity r where r.orderId = :orderId")
  Optional<PromoRedemptionEntity> findForUpdate(@Param("orderId") String orderId);
}
