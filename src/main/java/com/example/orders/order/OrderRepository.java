package com.example.orders.order;

import java.util.List;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface OrderRepository extends JpaRepository<OrderEntity, String> {

  List<OrderEntity> findAllByOrderByCreatedAtDesc(Pageable pageable);
}
