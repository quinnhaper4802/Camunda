package com.example.orders.scheduled;

import java.util.List;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ScheduledOrderRepository extends JpaRepository<ScheduledOrderEntity, String> {

  List<ScheduledOrderEntity> findByStatusOrderByPlaceAtAsc(ScheduledOrderEntity.Status status, Pageable page);

  List<ScheduledOrderEntity> findAllByOrderByUpdatedAtDesc(Pageable page);

  long countByStatus(ScheduledOrderEntity.Status status);
}
