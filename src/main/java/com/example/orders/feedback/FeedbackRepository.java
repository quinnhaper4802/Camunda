package com.example.orders.feedback;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface FeedbackRepository extends JpaRepository<FeedbackEntity, String> {

  @Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
  @Query("select f from FeedbackEntity f where f.orderId = :orderId")
  Optional<FeedbackEntity> findForUpdate(@Param("orderId") String orderId);

  List<FeedbackEntity> findByAskedAtAfter(Instant since);

  List<FeedbackEntity> findByAskedAtAfterOrderByAskedAtDesc(Instant since, Pageable page);
}
