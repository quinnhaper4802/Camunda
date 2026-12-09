package com.example.orders.ops;

import java.util.List;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface RepairRepository extends JpaRepository<RepairEntity, String> {

  List<RepairEntity> findByOrderIdOrderByCreatedAtDesc(String orderId);

  List<RepairEntity> findAllByOrderByCreatedAtDesc(Pageable pageable);
}
