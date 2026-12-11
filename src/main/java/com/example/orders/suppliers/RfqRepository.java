package com.example.orders.suppliers;

import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface RfqRepository extends JpaRepository<RfqEntity, String> {

  /** Locks the RFQ row: a supplier's answer and "Collect quotes" never run at the same time. */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select r from RfqEntity r where r.rfqId = :rfqId")
  Optional<RfqEntity> findForUpdate(@Param("rfqId") String rfqId);

  List<RfqEntity> findAllByOrderByCreatedAtDesc(Pageable pageable);

  List<RfqEntity> findByCreatedAtAfter(java.time.Instant from);

  List<RfqEntity> findBySkuOrderByCreatedAtDesc(String sku, Pageable pageable);
}
