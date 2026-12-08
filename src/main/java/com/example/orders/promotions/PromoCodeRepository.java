package com.example.orders.promotions;

import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PromoCodeRepository extends JpaRepository<PromoCodeEntity, String> {

  /** Locks the code row, so parallel orders can't use a limited code more often than allowed. */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select c from PromoCodeEntity c where c.code = :code")
  Optional<PromoCodeEntity> findForUpdate(@Param("code") String code);

  List<PromoCodeEntity> findAllByOrderByCodeAsc();
}
