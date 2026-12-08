package com.example.orders.recall;

import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface RecallRepository extends JpaRepository<RecallEntity, String> {

  List<RecallEntity> findAllByOrderByCreatedAtDesc();

  /** Reads a recall and locks its row until the transaction ends (SELECT ... FOR UPDATE). */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select r from RecallEntity r where r.recallId = :recallId")
  Optional<RecallEntity> findForUpdate(@Param("recallId") String recallId);
}
