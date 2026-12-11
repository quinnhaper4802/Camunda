package com.example.orders.alerts;

import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AlertRepository extends JpaRepository<AlertEntity, String> {

  Optional<AlertEntity> findFirstByRuleAndEndedAtIsNullOrderByRaisedAtDesc(String rule);

  List<AlertEntity> findByEndedAtIsNullOrderByRaisedAtDesc();

  List<AlertEntity> findByEndedAtIsNotNullOrderByEndedAtDesc(Pageable pageable);

  long countByEndedAtIsNullAndSeenAtIsNull();
}
