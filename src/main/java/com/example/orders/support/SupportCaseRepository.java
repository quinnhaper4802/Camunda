package com.example.orders.support;

import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface SupportCaseRepository extends JpaRepository<SupportCaseEntity, String> {

  List<SupportCaseEntity> findByOrderIdOrderByCreatedAtDesc(String orderId);

  List<SupportCaseEntity> findAllByOrderByCreatedAtDesc(Pageable pageable);

  @Query("select c.caseId from SupportCaseEntity c where c.processInstanceKey = :key")
  Optional<String> findCaseIdByProcessInstanceKey(@Param("key") Long key);

  /** Locks the case row: the API and the job workers of one case take turns. */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select c from SupportCaseEntity c where c.caseId = :caseId")
  Optional<SupportCaseEntity> findForUpdate(@Param("caseId") String caseId);

  @org.springframework.data.jpa.repository.Query("select c from SupportCaseEntity c where lower(c.customerEmail) = :email order by c.createdAt desc")
  List<SupportCaseEntity> ofCustomer(@org.springframework.data.repository.query.Param("email") String email);
}
