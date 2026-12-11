package com.example.orders.returns;

import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ReturnRepository extends JpaRepository<ReturnEntity, String> {

  List<ReturnEntity> findByOrderIdOrderByCreatedAtDesc(String orderId);

  List<ReturnEntity> findAllByOrderByCreatedAtDesc(Pageable pageable);

  @Query("select r.returnId from ReturnEntity r where r.processInstanceKey = :key")
  Optional<String> findReturnIdByProcessInstanceKey(@Param("key") Long key);

  /** Locks the return row, so a retried job can't put the same items back in stock twice. */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select r from ReturnEntity r where r.returnId = :returnId")
  Optional<ReturnEntity> findForUpdate(@Param("returnId") String returnId);

  @org.springframework.data.jpa.repository.Query("select r from ReturnEntity r where r.orderId in "
      + "(select o.orderId from OrderEntity o where lower(o.customerEmail) = :email) order by r.createdAt desc")
  List<ReturnEntity> ofCustomer(@org.springframework.data.repository.query.Param("email") String email);
}
