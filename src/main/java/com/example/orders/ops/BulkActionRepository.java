package com.example.orders.ops;

import java.util.List;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface BulkActionRepository extends JpaRepository<BulkActionEntity, String> {

  List<BulkActionEntity> findAllByOrderByCreatedAtDesc(Pageable pageable);
}
